package dev.mikeciav.wisp.model;

/** Snapshot of a pull request fetched during the review loop. */
public record PrState(PrLifecycle lifecycle, String headSha, String headRef) {}
