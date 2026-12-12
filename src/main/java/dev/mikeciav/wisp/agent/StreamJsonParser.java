package dev.mikeciav.wisp.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mikeciav.wisp.model.UsageSnapshot;
import java.time.Instant;

/** Parses one line of the Claude CLI's {@code --output-format stream-json} output. Never throws. */
public final class StreamJsonParser {

    private static final ObjectMapper JSON = new ObjectMapper();

    private StreamJsonParser() {}

    public static StreamEvent parse(String line, Instant now) {
        if (line == null || line.isBlank()) {
            return new StreamEvent.Other("unparseable");
        }
        JsonNode root;
        try {
            root = JSON.readTree(line);
        } catch (Exception e) {
            return new StreamEvent.Other("unparseable");
        }
        if (root == null || !root.isObject()) {
            return new StreamEvent.Other("unparseable");
        }
        String type = root.path("type").asText("");
        if (type.isEmpty()) {
            return new StreamEvent.Other("unknown");
        }
        return switch (type) {
            case "system" -> "init".equals(root.path("subtype").asText())
                    ? new StreamEvent.Init(root.path("session_id").asText(null))
                    : new StreamEvent.Other(type);
            case "rate_limit_event" -> new StreamEvent.RateLimit(usage(root.path("rate_limit_info"), now));
            case "result" -> new StreamEvent.Result(
                    root.path("is_error").asBoolean(false), root.path("result").asText(""));
            default -> new StreamEvent.Other(type);
        };
    }

    private static UsageSnapshot usage(JsonNode info, Instant now) {
        JsonNode windows = info.path("unifiedWindows");
        JsonNode five = windows.path("five_hour");
        JsonNode seven = windows.path("seven_day");
        return new UsageSnapshot(
                utilization(five),
                resetsAt(five),
                utilization(seven),
                resetsAt(seven),
                "rejected".equals(info.path("status").asText()),
                now);
    }

    private static double utilization(JsonNode window) {
        JsonNode u = window.path("utilization");
        return u.isNumber() ? u.asDouble() : 0.0;
    }

    private static Instant resetsAt(JsonNode window) {
        JsonNode r = window.path("resetsAt");
        return r.isNumber() ? Instant.ofEpochSecond(r.asLong()) : null;
    }
}
