package dev.mikeciav.wisp.model;

import java.util.List;

/** pauseSummary is nullable. */
public record IssueContext(
        IssueRef issue,
        String title,
        String body,
        List<IssueComment> trustedComments,
        List<ClosedBlocker> closedBlockers,
        String pauseSummary) {

    public IssueContext {
        trustedComments = trustedComments == null ? List.of() : List.copyOf(trustedComments);
        closedBlockers = closedBlockers == null ? List.of() : List.copyOf(closedBlockers);
    }
}
