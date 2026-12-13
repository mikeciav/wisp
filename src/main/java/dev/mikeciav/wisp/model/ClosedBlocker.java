package dev.mikeciav.wisp.model;

import java.util.List;

/** A closed blocker with the comments on it from people who have write access to its repository. */
public record ClosedBlocker(Blocker blocker, List<IssueComment> trustedComments) {

    public ClosedBlocker {
        trustedComments = trustedComments == null ? List.of() : List.copyOf(trustedComments);
    }
}
