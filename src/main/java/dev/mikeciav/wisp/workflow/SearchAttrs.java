package dev.mikeciav.wisp.workflow;

import io.temporal.common.SearchAttributeKey;

/** The search attributes that make issue workflows filterable in the Temporal UI. */
public final class SearchAttrs {

    public static final SearchAttributeKey<String> REPO = SearchAttributeKey.forKeyword("WispRepo");
    public static final SearchAttributeKey<Long> ISSUE = SearchAttributeKey.forLong("WispIssue");
    public static final SearchAttributeKey<String> PHASE = SearchAttributeKey.forKeyword("WispPhase");

    public static final String CLAIMING = "claiming";
    public static final String PREPARING = "preparing";
    public static final String RUNNING = "running";
    public static final String PAUSING = "pausing";
    public static final String PAUSED = "paused";
    public static final String IN_REVIEW = "in-review";
    public static final String DONE = "done";
    public static final String HANDED_BACK = "handed-back";
    public static final String UNCLAIMED = "unclaimed";

    private SearchAttrs() {}
}
