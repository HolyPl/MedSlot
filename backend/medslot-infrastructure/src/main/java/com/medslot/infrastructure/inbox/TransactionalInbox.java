package com.medslot.infrastructure.inbox;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Internal one-message adapter. Queue, tenant, consumer and accepted type are trusted configuration. */
public final class TransactionalInbox {
    @FunctionalInterface public interface Effect { void apply(JdbcTemplate transactionJdbc, String envelope); }
    public enum Result { EMPTY, APPLIED, DUPLICATE, RETRY, REJECTED }
    private static final int MAX_BYTES=65536;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final String tenant, consumer, eventType;
    private final Effect effect;
    private final int maxFailures;
    private static final class Permanent extends RuntimeException {
        final String code;
        Permanent(String code){super(code);this.code=code;}
    }
    public TransactionalInbox(DataSource ds,String trustedTenant,String consumerId,String acceptedEventType,
                              int maxFailures,Effect effect) {
        if(trustedTenant==null||trustedTenant.isBlank()||consumerId==null||consumerId.isBlank()
                ||acceptedEventType==null||acceptedEventType.isBlank()||maxFailures<1)
            throw new IllegalArgumentException("Invalid inbox configuration");
        this.jdbc=new JdbcTemplate(ds);this.transaction=new TransactionTemplate(new DataSourceTransactionManager(ds));
        this.tenant=trustedTenant;this.consumer=consumerId;this.eventType=acceptedEventType;
        this.maxFailures=maxFailures;this.effect=java.util.Objects.requireNonNull(effect);
    }
    public Result consumeOne(Channel channel,String queue) throws Exception {return consumeOne(channel,queue,()->{});}
    // Test barrier after authoritative commit, before broker ACK. Error emulates abrupt caller termination.
    public Result consumeOne(Channel channel,String queue,Runnable afterCommit) throws Exception {
        if(TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Inbox must own its commit boundary before ACK");
        GetResponse message=channel.basicGet(queue,false);
        if(message==null)return Result.EMPTY;
        var body=message.getBody();
        String digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        String id=message.getProps().getMessageId();
        String key=(id==null||id.isBlank()||id.length()>256)?"sha256:"+digest:id;
        Result result;
        try {
            if(body.length>MAX_BYTES)throw new Permanent("BODY_TOO_LARGE");
            if(id==null||id.isBlank()||id.length()>256)throw new Permanent("INVALID_MESSAGE_ID");
            var headers=message.getProps().getHeaders();
            if(headers==null||headers.get("tenantId")==null||!tenant.equals(headers.get("tenantId").toString()))
                throw new Permanent("TENANT_MISMATCH");
            if(!"application/json".equals(message.getProps().getContentType()))throw new Permanent("INVALID_CONTENT_TYPE");
            String json;
            try {json=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();}
            catch(java.nio.charset.CharacterCodingException invalid){throw new Permanent("INVALID_UTF8");}
            final String eventId=id;
            result=transaction.execute(status->apply(eventId,json,key,digest));
        } catch(RuntimeException failure) {
            String reason=failure instanceof Permanent p?p.code:"HANDLER_OR_DATABASE_FAILURE";
            // This separate autocommit occurs only AFTER protected effect + inbox transaction rolled back.
            // If it fails, leave delivery unacked; caller must close/recover channel, never pretend success.
            Integer count=jdbc.queryForObject("""
                INSERT INTO inbox_delivery_failure(tenant_id,consumer_id,message_key,body_digest,reason,failure_count)
                VALUES (?,?,?,?,?,1)
                ON CONFLICT(tenant_id,consumer_id,message_key,body_digest) DO UPDATE
                  SET failure_count=inbox_delivery_failure.failure_count+1,reason=EXCLUDED.reason,last_failed_at=clock_timestamp()
                RETURNING failure_count
                """,Integer.class,tenant,consumer,key,digest,reason);
            boolean retry=!(failure instanceof Permanent)&&count<maxFailures;
            channel.basicNack(message.getEnvelope().getDeliveryTag(),false,retry);
            return retry?Result.RETRY:Result.REJECTED;
        }
        afterCommit.run(); // ACK errors and crashes must not be confused with handler failure/reexecution.
        channel.basicAck(message.getEnvelope().getDeliveryTag(),false);
        return result;
    }
    private Result apply(String id,String json,String key,String digest) {
        // PG parses JSON, type/identity checks are before the callback; invalid JSON permanently rejects below.
        java.util.Map<String,Object> parsed;
        try {
            parsed=jdbc.queryForMap("""
                SELECT jsonb_typeof(j) AS root_type,j->>'eventId' AS event_id,j->>'tenantId' AS tenant_id,
                  j->>'eventType' AS event_type,j->>'schemaVersion' AS schema_version,
                  jsonb_typeof(j->'eventId') AS id_type,jsonb_typeof(j->'tenantId') AS tenant_type,
                  jsonb_typeof(j->'schemaVersion') AS version_type,jsonb_typeof(j->'eventType') AS event_type_kind,
                  jsonb_typeof(j->'payload') AS payload_type
                FROM (SELECT ?::jsonb AS j) input
                """,json);
        } catch(org.springframework.dao.DataAccessException bad) {
            Throwable cause=bad;while(cause!=null) {
                if(cause instanceof java.sql.SQLException sql&&"22P02".equals(sql.getSQLState()))throw new Permanent("INVALID_JSON");
                cause=cause.getCause();
            }
            throw bad;
        }
        if(!"object".equals(parsed.get("root_type"))||!"string".equals(parsed.get("id_type"))
                ||!"string".equals(parsed.get("tenant_type"))||!"number".equals(parsed.get("version_type"))
                ||!"string".equals(parsed.get("event_type_kind"))||!"object".equals(parsed.get("payload_type"))||!"1".equals(parsed.get("schema_version"))
                ||!eventType.equals(parsed.get("event_type")))throw new Permanent("UNSUPPORTED_ENVELOPE");
        if(!id.equals(parsed.get("event_id"))||!tenant.equals(parsed.get("tenant_id")))throw new Permanent("IDENTITY_MISMATCH");
        // Duplicate JSON keys are not accepted: jsonb would otherwise silently keep only the final value.
        if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT ?::text IS JSON OBJECT WITH UNIQUE KEYS",Boolean.class,json)))
            throw new Permanent("DUPLICATE_JSON_KEYS");
        int inserted=jdbc.update("""
            INSERT INTO inbox_event(tenant_id,consumer_id,event_id,envelope) VALUES (?,?,?,?::jsonb)
            ON CONFLICT(tenant_id,consumer_id,event_id) DO NOTHING
            """,tenant,consumer,id,json);
        if(inserted==0) {
            boolean same=Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT envelope=?::jsonb FROM inbox_event WHERE tenant_id=? AND consumer_id=? AND event_id=? FOR UPDATE
                """,Boolean.class,json,tenant,consumer,id));
            if(!same)throw new Permanent("EVENT_CONTENT_CONFLICT");
            return Result.DUPLICATE;
        }
        Integer failures=jdbc.queryForObject("""
            SELECT COALESCE(MAX(failure_count),0) FROM inbox_delivery_failure
            WHERE tenant_id=? AND consumer_id=? AND message_key=? AND body_digest=?
            """,Integer.class,tenant,consumer,key,digest);
        if(failures>=maxFailures)throw new Permanent("RETRY_EXHAUSTED");
        effect.apply(jdbc,json); // SQL effects MUST use this same transaction-bound JdbcTemplate, no network.
        return Result.APPLIED;
    }
}
