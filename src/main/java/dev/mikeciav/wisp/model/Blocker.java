package dev.mikeciav.wisp.model;

/** stateReason is "completed", "not_planned" or null. title and body are null when GitHub did not send them. */
public record Blocker(IssueRef issue, boolean open, String stateReason, String title, String body) {}
