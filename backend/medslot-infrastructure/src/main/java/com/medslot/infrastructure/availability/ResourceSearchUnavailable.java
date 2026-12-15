package com.medslot.infrastructure.availability;

/** Necessary database/snapshot read failure; never converted into an empty READY or availability result. */
public final class ResourceSearchUnavailable extends RuntimeException {
    public ResourceSearchUnavailable(Throwable cause) { super("resource search read unavailable", cause); }
    public ResourceSearchUnavailable(String message) { super(message); }
}
