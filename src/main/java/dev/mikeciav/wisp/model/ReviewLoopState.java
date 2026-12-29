package dev.mikeciav.wisp.model;

import java.util.Collections;
import java.util.Set;
import java.util.TreeSet;

/** Compact review-loop state carried across Temporal continue-as-new. */
public record ReviewLoopState(
        int prNumber,
        String branch,
        Set<String> handledIds,
        String handledCiSha) {

    public ReviewLoopState {
        handledIds = handledIds == null || handledIds.isEmpty()
                ? Set.of()
                : Collections.unmodifiableSet(new TreeSet<>(handledIds));
    }
}
