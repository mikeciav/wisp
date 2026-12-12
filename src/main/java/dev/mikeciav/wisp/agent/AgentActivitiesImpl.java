package dev.mikeciav.wisp.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.model.AgentOutcome;
import dev.mikeciav.wisp.model.AgentRequest;
import dev.mikeciav.wisp.model.AgentStatus;
import dev.mikeciav.wisp.safety.SecretLeak;
import dev.mikeciav.wisp.safety.SecretScanner;
import io.temporal.activity.Activity;
import io.temporal.activity.ActivityExecutionContext;
import io.temporal.failure.ApplicationFailure;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

@Component
public class AgentActivitiesImpl implements AgentActivities {

    public static final String AGENT_RUN_FAILED = "AgentRunFailed";

    /** A result file is a few short strings; anything bigger is not one. */
    static final int MAX_RESULT_BYTES = 1 << 20;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ClaudeCliRunner runner;
    private final AccountRegistry accounts;

    public AgentActivitiesImpl(ClaudeCliRunner runner, AccountRegistry accounts) {
        this.runner = runner;
        this.accounts = accounts;
    }

    @Override
    public AgentOutcome runAgent(AgentRequest req) {
        ActivityExecutionContext ctx = Activity.getExecutionContext();
        AtomicLong events = new AtomicLong();
        ClaudeCliRunner.RunResult r;
        try {
            // Heartbeat details are only an event count: never anything from the stream.
            r = runner.run(req, ev -> ctx.heartbeat(events.incrementAndGet()), () -> ctx.heartbeat(events.get()));
        } catch (UncheckedIOException e) {
            throw failed("Agent run failed: " + e.getMessage());
        }
        try {
            return outcome(req, r);
        } finally {
            ClaudeCliRunner.deleteTree(r.resultFile().getParent());
        }
    }

    private AgentOutcome outcome(AgentRequest req, ClaudeCliRunner.RunResult r) {
        String log = r.streamLog().toString();
        if (r.pausedForUsage()) {
            return new AgentOutcome(AgentStatus.PAUSED, null, null, null, null, r.sessionId(),
                    r.lastUsage().resumeAt(req.usagePauseAt()), log);
        }
        if (r.exit() != 0) {
            throw failed("Claude exited with code " + r.exit() + "\n" + r.outputTail());
        }
        String json = readResult(r);
        List<String> leaked = new SecretScanner(accounts.namedSecretValues()).leakedNames(json);
        if (!leaked.isEmpty()) {
            throw SecretLeak.of(leaked);
        }
        JsonNode node;
        try {
            node = JSON.readTree(json);
        } catch (IOException e) {
            throw failed("Result file is not valid JSON\n" + r.outputTail());
        }
        if (node == null || !node.isObject()) {
            throw failed("Result file is not a JSON object\n" + r.outputTail());
        }
        return switch (node.path("status").asText("")) {
            case "done" -> new AgentOutcome(AgentStatus.DONE, text(node, "summary"), text(node, "prTitle"),
                    text(node, "commitMessage"), null, r.sessionId(), null, log);
            case "blocked" -> new AgentOutcome(AgentStatus.BLOCKED, null, null, null, text(node, "handback"),
                    r.sessionId(), null, log);
            default -> throw failed("Result file has no valid status (want \"done\" or \"blocked\")\n" + r.outputTail());
        };
    }

    /** Reads the agent-written result file without following symlinks, capped in size. */
    private static String readResult(ClaudeCliRunner.RunResult r) {
        Path file = r.resultFile();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw failed("Claude exited 0 without writing a result file\n" + r.outputTail());
        }
        try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = in.readNBytes(MAX_RESULT_BYTES + 1);
            if (bytes.length > MAX_RESULT_BYTES) {
                throw failed("Result file is larger than " + MAX_RESULT_BYTES + " bytes");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw failed("Result file could not be read\n" + r.outputTail());
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static ApplicationFailure failed(String message) {
        return ApplicationFailure.newFailure(message, AGENT_RUN_FAILED);
    }
}
