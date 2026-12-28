package dev.mikeciav.wisp.model;

import java.util.Set;

/** Compact review-loop state carried across Temporal continue-as-new. */
public record ReviewLoopState(
        int prNumber,
        String branch,
        Set<String> handledIds,
        String handledCiSha) {

    public ReviewLoopState {
        handledIds = handledIds == null ? Set.of() : Set.copyOf(handledIds);
    }
}
