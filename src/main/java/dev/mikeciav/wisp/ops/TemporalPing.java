package dev.mikeciav.wisp.ops;

/** Checks that the Temporal server is reachable. */
public interface TemporalPing {

    /** A short description of the server (e.g. its version). Throws if the server cannot be reached. */
    String ping();
}
