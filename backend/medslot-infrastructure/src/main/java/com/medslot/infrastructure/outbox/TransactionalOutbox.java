package com.medslot.infrastructure.outbox;

import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** Internal Java adapter, not an authenticated API or a business payload validator. */
public final class TransactionalOutbox {
    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate mandatory;

    public TransactionalOutbox(DataSource dataSource) {
        this.dataSource = dataSource;
        this.jdbc = new JdbcTemplate(dataSource);
        this.mandatory = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        mandatory.setPropagationBehavior(TransactionDefinition.PROPAGATION_MANDATORY);
    }

    /** Caller supplies trusted tenant context and a previously validated immutable envelope.
     * Joins the caller's JDBC transaction; never starts an independent business transaction.
     */
    public void append(String trustedTenantId, String eventId, String envelopeJson) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.hasResource(dataSource)) {
            throw new IllegalStateException("Outbox requires the caller's transaction and DataSource");
        }
        mandatory.executeWithoutResult(status -> {
            if (trustedTenantId == null || trustedTenantId.isBlank()
                    || eventId == null || eventId.isBlank() || envelopeJson == null) {
                throw new IllegalArgumentException("Invalid outbox identity or envelope");
            }
            // No ON CONFLICT: any duplicate identity fails the entire transaction.
            // Table constraints bind the JSON identity/tenant to these trusted columns.
            var c=com.medslot.infrastructure.observation.Observation.outboxContext(trustedTenantId);
            if(c==null) {
                jdbc.update("INSERT INTO outbox_event(event_id,tenant_id,envelope) VALUES (?, ?, ?::jsonb)",eventId,trustedTenantId,envelopeJson);
            } else {
                jdbc.update("INSERT INTO outbox_event(event_id,tenant_id,envelope,trace_id,correlation_id,trace_parent_id) VALUES (?,?,?::jsonb,?,?,?)",eventId,trustedTenantId,envelopeJson,c.trace(),c.correlation(),c.span());
                com.medslot.infrastructure.observation.Observation.outboxStored(c);
            }
        });
    }
}
