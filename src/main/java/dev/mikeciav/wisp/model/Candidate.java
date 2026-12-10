package dev.mikeciav.wisp.model;

import java.util.Set;

public record Candidate(IssueRef issue, String account, Set<TriggerSignal> signals) {}
