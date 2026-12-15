package com.medslot.infrastructure.availability;

/** Raised inside bounded enumeration/computation; converted to an explicit UNKNOWN/INCOMPLETE diagnostic. */
public final class SearchBudgetExceeded extends RuntimeException {
    private final String dimension;
    private final long limit;
    private final long observed;
    public SearchBudgetExceeded(String dimension, long limit, long observed) {
        super("search budget exceeded: " + dimension);
        this.dimension = dimension; this.limit = limit; this.observed = observed;
    }
    public String dimension() { return dimension; }
    public long limit() { return limit; }
    public long observed() { return observed; }
}
