package dev.mikeciav.wisp.model;

import static org.assertj.core.api.Assertions.assertThat;

import dev.mikeciav.wisp.safety.Marker;
import dev.mikeciav.wisp.safety.MarkerType;
import io.temporal.common.converter.DataConverter;
import io.temporal.common.converter.DefaultDataConverter;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class PayloadRoundTripTest {

    private final DataConverter converter = DefaultDataConverter.newDefaultInstance();

    private <T> void roundTrip(T value) {
        var payload = converter.toPayload(value).orElseThrow();
        @SuppressWarnings("unchecked")
        T back = (T) converter.fromPayload(payload, value.getClass(), value.getClass());
        assertThat(back).isEqualTo(value);
    }

    @Test
    void recordsSurviveTemporalDataConverter() {
        Instant t = Instant.parse("2026-12-09T10:15:30Z");
        IssueRef ref = new IssueRef("o", "r", 7);
        Candidate candidate = new Candidate(ref, "mike", Set.of(TriggerSignal.PROJECT, TriggerSignal.LABEL));
        IssueComment comment = new IssueComment(1L, "mike", "hi", t);
        Blocker blocker = new Blocker(new IssueRef("o", "r", 3), false, "not_planned", "t", "b");
        ClosedBlocker closed = new ClosedBlocker(blocker, List.of(comment));

        roundTrip(ref);
        roundTrip(candidate);
        roundTrip(comment);
        roundTrip(blocker);
        roundTrip(closed);
        roundTrip(new IssueContext(ref, "title", "body", List.of(comment), List.of(closed), "paused"));
        roundTrip(new RepoConfig("make setup", true));
        roundTrip(new Workspace("/w", "wisp/issue-7", "main", true));
        roundTrip(new AgentRequest("mike", "/w", "prompt", 0.9));
        roundTrip(new AgentOutcome(AgentStatus.DONE, "s", "pr", "msg", null, "sess", t, "/log"));
        roundTrip(new UsageSnapshot(0.5, t, 0.9, t.plusSeconds(60), false, t));
        roundTrip(new Eligibility(Eligibility.Kind.BLOCKED, List.of(ref), 2));
        roundTrip(new IssueWorkflowInput(candidate, 1, true, 0.9, Duration.ofMinutes(90), Duration.ofMinutes(5)));
        roundTrip(new IssueWorkflowInput(candidate, 1, true, 0.9, Duration.ofMinutes(90), Duration.ofMinutes(5),
                new ReviewLoopState(12, "wisp/issue-7", Set.of("comment:1", "review:2"), "sha-1")));
        roundTrip(new PrState(PrLifecycle.OPEN, "sha-1", "wisp/issue-7"));
        roundTrip(new Marker(MarkerType.PAUSED, Map.of("until", "x")));
        roundTrip(IssueResult.PR_MERGED);
        roundTrip(IssueResult.PR_CLOSED);
    }

    @Test
    void candidateSignalsAreCanonicalAndUnmodifiable() {
        IssueRef ref = new IssueRef("o", "r", 7);
        var both = new Candidate(ref, "mike", Set.of(TriggerSignal.LABEL, TriggerSignal.PROJECT));
        assertThat(both.signals()).containsExactly(TriggerSignal.PROJECT, TriggerSignal.LABEL);
        assertThat(new Candidate(ref, "mike", null).signals()).isEmpty();
        roundTrip(new Candidate(ref, "mike", Set.of()));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> both.signals().clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void listFieldsAreCopiedAndNullBecomesEmpty() {
        IssueRef ref = new IssueRef("o", "r", 7);
        var ctx = new IssueContext(ref, "t", "b", null, null, null);
        assertThat(ctx.trustedComments()).isEmpty();
        assertThat(ctx.closedBlockers()).isEmpty();
        var src = new java.util.ArrayList<>(List.of(ref));
        var el = new Eligibility(Eligibility.Kind.BLOCKED, src, 1);
        src.clear();
        assertThat(el.openBlockers()).containsExactly(ref);
        assertThat(new Eligibility(Eligibility.Kind.ELIGIBLE, null, 0).openBlockers()).isEmpty();
    }
}
