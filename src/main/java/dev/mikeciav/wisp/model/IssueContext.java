package dev.mikeciav.wisp.model;

import java.util.List;

/** pauseSummary is nullable. */
public record IssueContext(
        IssueRef issue,
        String title,
        String body,
        List<IssueComment> trustedComments,
        List<Blocker> notPlannedBlockers,
        String pauseSummary) {}
