package com.medslot.infrastructure.availability;

import java.time.Duration;

/** Engineering budgets (technical limits, not clinical or institutional rules). */
public record SearchBudgets(
    int maxItems,
    Duration maxWindow,
    int maxEnumerationConfigurations,
    int maxSelectedUnits,
    int maxIntervalRows,
    int maxOutputStartDomains,
    int maxResponseBytes,
    Duration sqlStatementTimeout,
    Duration readTransactionTimeout,
    Duration computationTimeout
) {
    public SearchBudgets {
        if (maxItems < 1 || maxWindow == null || maxWindow.isZero() || maxWindow.isNegative()
            || maxEnumerationConfigurations < 1 || maxSelectedUnits < 1 || maxIntervalRows < 1
            || maxOutputStartDomains < 1 || maxResponseBytes < 1
            || sqlStatementTimeout == null || sqlStatementTimeout.isZero() || sqlStatementTimeout.isNegative()
            || readTransactionTimeout == null || readTransactionTimeout.isZero() || readTransactionTimeout.isNegative()
            || computationTimeout == null || computationTimeout.isZero() || computationTimeout.isNegative()) {
            throw new IllegalArgumentException("invalid search budgets");
        }
    }

    public static SearchBudgets defaults() {
        return new SearchBudgets(
            20, Duration.ofHours(168),
            2000, 20000,
            200000, 50000,
            8 * 1024 * 1024,
            Duration.ofSeconds(3), Duration.ofSeconds(5), Duration.ofSeconds(5));
    }
}
