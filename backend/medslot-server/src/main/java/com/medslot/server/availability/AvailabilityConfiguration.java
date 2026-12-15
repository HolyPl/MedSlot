package com.medslot.server.availability;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.medslot.infrastructure.availability.ResourceSearchService;
import com.medslot.infrastructure.availability.SearchBudgets;
import com.medslot.infrastructure.identity.IdentityService;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration @Profile("identity")
public class AvailabilityConfiguration {
    @Bean
    ResourceSearchService resourceSearchService(IdentityService identity, ObjectMapper responseMapper,
        @Value("${medslot.search.max-items:20}") int maxItems,
        @Value("${medslot.search.max-window-seconds:604800}") long maxWindowSeconds,
        @Value("${medslot.search.max-enumerated-configurations:2000}") int maxEnumeratedConfigurations,
        @Value("${medslot.search.max-selected-units:20000}") int maxSelectedUnits,
        @Value("${medslot.search.max-interval-rows:200000}") int maxIntervalRows,
        @Value("${medslot.search.max-output-start-domains:50000}") int maxOutputStartDomains,
        @Value("${medslot.search.max-response-bytes:8388608}") int maxResponseBytes,
        @Value("${medslot.search.sql-statement-timeout-ms:3000}") long sqlStatementTimeoutMs,
        @Value("${medslot.search.read-transaction-timeout-ms:5000}") long readTransactionTimeoutMs,
        @Value("${medslot.search.computation-timeout-ms:5000}") long computationTimeoutMs) {
        var budgets = new SearchBudgets(maxItems, Duration.ofSeconds(maxWindowSeconds),
            maxEnumeratedConfigurations, maxSelectedUnits, maxIntervalRows, maxOutputStartDomains,
            maxResponseBytes, Duration.ofMillis(sqlStatementTimeoutMs), Duration.ofMillis(readTransactionTimeoutMs),
            Duration.ofMillis(computationTimeoutMs));
        return new ResourceSearchService(identity, budgets, responseMapper);
    }
}
