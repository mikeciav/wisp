package dev.mikeciav.wisp.model;

/** stateReason is "completed", "not_planned" or null. */
public record Blocker(IssueRef issue, boolean open, String stateReason) {}
