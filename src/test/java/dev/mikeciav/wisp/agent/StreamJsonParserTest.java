package dev.mikeciav.wisp.agent;

import static org.assertj.core.api.Assertions.assertThat;

import dev.mikeciav.wisp.model.UsageSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class StreamJsonParserTest {

    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
    private static final String RATE_LIMIT = "{\"type\": \"rate_limit_event\", \"rate_limit_info\": {\"status\": \"allowed\", "
            + "\"unifiedWindows\": {\"five_hour\": {\"utilization\": 0.14, \"resetsAt\": 1796884200, \"status\": \"allowed\"}, "
            + "\"seven_day\": {\"utilization\": 0.08, \"resetsAt\": 1797127200, \"status\": \"allowed\"}}}}";

    private static List<StreamEvent> fixture(String name) throws IOException {
        return Files.readAllLines(Path.of("src/test/resources/stream", name)).stream()
                .map(l -> StreamJsonParser.parse(l, NOW))
                .toList();
    }

    @Test
    void parsesRateLimitEvent() {
        var ev = (StreamEvent.RateLimit) StreamJsonParser.parse(RATE_LIMIT, NOW);
        UsageSnapshot u = ev.usage();
        assertThat(u.fiveHour()).isEqualTo(0.14);
        assertThat(u.sevenDay()).isEqualTo(0.08);
        assertThat(u.fiveHourResetsAt()).isEqualTo(Instant.ofEpochSecond(1796884200));
        assertThat(u.sevenDayResetsAt()).isEqualTo(Instant.ofEpochSecond(1797127200));
        assertThat(u.rejected()).isFalse();
        assertThat(u.observedAt()).isEqualTo(NOW);
    }

    @Test
    void parsesInitSessionId() {
        var ev = StreamJsonParser.parse("{\"type\":\"system\",\"subtype\":\"init\",\"session_id\":\"s1\"}", NOW);
        assertThat(ev).isEqualTo(new StreamEvent.Init("s1"));
    }

    @Test
    void parsesResult() {
        assertThat(StreamJsonParser.parse("{\"type\":\"result\",\"is_error\":true,\"result\":\"boom\"}", NOW))
                .isEqualTo(new StreamEvent.Result(true, "boom"));
    }

    @Test
    void garbageLineIsOther() {
        for (String line : new String[] {null, "", "  ", "not json", "[1,2]", "42", "{broken"}) {
            assertThat(StreamJsonParser.parse(line, NOW)).isEqualTo(new StreamEvent.Other("unparseable"));
        }
    }

    @Test
    void unknownOrMissingTypeIsOther() {
        assertThat(StreamJsonParser.parse("{\"type\":\"assistant\"}", NOW)).isEqualTo(new StreamEvent.Other("assistant"));
        assertThat(StreamJsonParser.parse("{\"foo\":1}", NOW)).isEqualTo(new StreamEvent.Other("unknown"));
    }

    @Test
    void missingWindowIsZeroWithNullReset() {
        var ev = (StreamEvent.RateLimit) StreamJsonParser.parse(
                "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"allowed\","
                        + "\"unifiedWindows\":{\"five_hour\":{\"utilization\":\"x\"}}}}",
                NOW);
        assertThat(ev.usage().fiveHour()).isZero();
        assertThat(ev.usage().sevenDay()).isZero();
        assertThat(ev.usage().fiveHourResetsAt()).isNull();
        assertThat(ev.usage().sevenDayResetsAt()).isNull();
    }

    @Test
    void outOfRangeResetIsNull() {
        var ev = (StreamEvent.RateLimit) StreamJsonParser.parse(
                "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"unifiedWindows\":{"
                        + "\"five_hour\":{\"utilization\":0.5,\"resetsAt\":1e30},"
                        + "\"seven_day\":{\"utilization\":0.5,\"resetsAt\":\"soon\"}}}}",
                NOW);
        assertThat(ev.usage().fiveHourResetsAt()).isNull();
        assertThat(ev.usage().sevenDayResetsAt()).isNull();
        assertThat(ev.usage().fiveHour()).isEqualTo(0.5);
    }

    @Test
    void windowlessRateLimitEventIsOther() {
        var other = new StreamEvent.Other("rate_limit_event");
        assertThat(StreamJsonParser.parse("{\"type\":\"rate_limit_event\"}", NOW)).isEqualTo(other);
        assertThat(StreamJsonParser.parse(
                        "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"allowed\",\"unifiedWindows\":{}}}", NOW))
                .isEqualTo(other);
        var rejected = StreamJsonParser.parse(
                "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"status\":\"rejected\"}}", NOW);
        assertThat(((StreamEvent.RateLimit) rejected).usage().rejected()).isTrue();
    }

    @Test
    void singleWindowKeepsMissingAsZero() {
        var ev = (StreamEvent.RateLimit) StreamJsonParser.parse(
                "{\"type\":\"rate_limit_event\",\"rate_limit_info\":{\"unifiedWindows\":{"
                        + "\"seven_day\":{\"utilization\":0.7,\"resetsAt\":1797127200}}}}",
                NOW);
        assertThat(ev.usage().fiveHour()).isZero();
        assertThat(ev.usage().sevenDay()).isEqualTo(0.7);
    }

    @Test
    void normalFixture() throws IOException {
        List<StreamEvent> events = fixture("normal.jsonl");
        assertThat(events).hasSize(4);
        assertThat(events.get(0)).isEqualTo(new StreamEvent.Init("sess-abc-123"));
        assertThat(events.get(1)).isEqualTo(new StreamEvent.Other("assistant"));
        assertThat(((StreamEvent.RateLimit) events.get(2)).usage().over(0.90)).isFalse();
        assertThat(events.get(3)).isEqualTo(new StreamEvent.Result(false, "done"));
    }

    @Test
    void overSevenDayFixture() throws IOException {
        var usage = ((StreamEvent.RateLimit) fixture("over-seven-day.jsonl").get(1)).usage();
        assertThat(usage.sevenDay()).isGreaterThan(0.90);
        assertThat(usage.over(0.90)).isTrue();
        assertThat(usage.resumeAt(0.90)).isEqualTo(Instant.ofEpochSecond(1797127200));
    }

    @Test
    void rejectedFixture() throws IOException {
        List<StreamEvent> events = fixture("rejected.jsonl");
        assertThat(((StreamEvent.RateLimit) events.get(1)).usage().rejected()).isTrue();
        assertThat(events.get(2)).isEqualTo(new StreamEvent.Result(true, "limit reached"));
    }
}
