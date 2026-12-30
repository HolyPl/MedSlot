package com.medslot.server.notification;

import com.medslot.infrastructure.identity.IdentityService;
import com.medslot.infrastructure.notification.*;
import com.rabbitmq.client.ConnectionFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;

@Configuration
@Profile("identity")
public class PatientNotificationConfiguration {
    @Bean PatientNotificationService patientNotificationService(IdentityService identity){return new PatientNotificationService(identity.dataSource(),identity);}
    @Bean @ConditionalOnProperty(name="medslot.notice.worker.enabled",havingValue="true",matchIfMissing=true)
    PatientNoticeWorker patientNoticeWorker(IdentityService identity,PatientNotificationService service,
        @Value("${medslot.notice.queue:ms.patient.notice.v1}")String queue) {
        var factory=new ConnectionFactory();
        factory.setHost(env("MEDSLOT_MQ_HOST","127.0.0.1"));factory.setPort(Integer.parseInt(env("MEDSLOT_MQ_PORT","45672")));
        factory.setUsername(env("MEDSLOT_MQ_USER","medslot"));factory.setPassword(env("MEDSLOT_MQ_PASSWORD",""));
        factory.setAutomaticRecoveryEnabled(false);factory.setConnectionTimeout(1500);factory.setHandshakeTimeout(1500);factory.setChannelRpcTimeout(3000);
        return new PatientNoticeWorker(service,new NotificationMqPipeline(identity.dataSource(),factory,queue),factory);
    }
    private static String env(String name,String fallback){String v=System.getenv(name);return v==null||v.isBlank()?fallback:v;}
}
