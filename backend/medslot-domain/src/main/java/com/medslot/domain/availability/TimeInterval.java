package com.medslot.domain.availability;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/** Exact, non-empty half-open interval; no timezone interpretation or grid rounding. */
public record TimeInterval(Instant start, Instant end) {
    public TimeInterval {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        if (!start.isBefore(end)) throw new IllegalArgumentException("start must be before end");
    }

    public Duration duration() {
        return Duration.between(start, end);
    }
}
