package dev.mikeciav.wisp.model;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

public record Candidate(IssueRef issue, String account, Set<TriggerSignal> signals) {

    public Candidate {
        EnumSet<TriggerSignal> canonical = EnumSet.noneOf(TriggerSignal.class);
        if (signals != null) {
            canonical.addAll(signals);
        }
        signals = Collections.unmodifiableSet(canonical);
    }
}
