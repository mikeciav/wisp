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
        Blocker blocker = new Blocker(new IssueRef("o", "r", 3), false, "not_planned");

        roundTrip(ref);
        roundTrip(candidate);
        roundTrip(comment);
        roundTrip(blocker);
        roundTrip(new IssueContext(ref, "title", "body", List.of(comment), List.of(blocker), "paused"));
        roundTrip(new RepoConfig("make setup", true));
        roundTrip(new Workspace("/w", "wisp/issue-7", "main", true));
        roundTrip(new AgentRequest("mike", "/w", "prompt", 0.9));
        roundTrip(new AgentOutcome(AgentStatus.DONE, "s", "pr", "msg", null, "sess", t, "/log"));
        roundTrip(new UsageSnapshot(0.5, t, 0.9, t.plusSeconds(60), false, t));
        roundTrip(new Eligibility(Eligibility.Kind.BLOCKED, List.of(ref), 2));
        roundTrip(new IssueWorkflowInput(candidate, 1, true, 0.9, Duration.ofMinutes(90), Duration.ofMinutes(5)));
        roundTrip(new Marker(MarkerType.PAUSED, Map.of("until", "x")));
        roundTrip(IssueResult.PR_OPENED);
    }
}
