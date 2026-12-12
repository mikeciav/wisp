package dev.mikeciav.wisp.model;

import java.util.List;

public record Eligibility(Kind kind, List<IssueRef> openBlockers, int handbacks) {

    public Eligibility {
        openBlockers = openBlockers == null ? List.of() : List.copyOf(openBlockers);
    }

    public enum Kind { ELIGIBLE, BLOCKED, CAP_REACHED, NOT_OPTED_IN }
}
