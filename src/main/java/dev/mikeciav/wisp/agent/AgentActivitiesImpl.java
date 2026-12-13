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
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

@Component
public class AgentActivitiesImpl implements AgentActivities {

    public static final String AGENT_RUN_FAILED = "AgentRunFailed";

    /** A result file is a few short strings; anything bigger is not one. */
    static final int MAX_RESULT_BYTES = 1 << 20;

    private static final String ROOT = "root";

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
            // Work the agent finished before the pause landed (clean exit, valid result) is kept.
            if (r.exit() == 0 && Files.exists(r.resultFile(), LinkOption.NOFOLLOW_LINKS)) {
                try {
                    return parse(r, log);
                } catch (ApplicationFailure e) {
                    if (SecretLeak.TYPE.equals(e.getType())) {
                        throw e;
                    }
                }
            }
            // A pause before the init event leaves sessionId null; resuming then starts a fresh session.
            return new AgentOutcome(AgentStatus.PAUSED, null, null, null, null, r.sessionId(),
                    r.lastUsage().resumeAt(req.usagePauseAt()), log);
        }
        if (r.exit() != 0) {
            throw failed("Claude exited with code " + r.exit() + "\n" + r.outputTail());
        }
        return parse(r, log);
    }

    private AgentOutcome parse(ClaudeCliRunner.RunResult r, String log) {
        String json = readResult(r, runner.runsAsAgent() ? ROOT : null);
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
            case "done" -> {
                require(node, r, "summary", "prTitle", "commitMessage");
                yield new AgentOutcome(AgentStatus.DONE, text(node, "summary"), text(node, "prTitle"),
                        text(node, "commitMessage"), null, r.sessionId(), null, log);
            }
            case "blocked" -> {
                require(node, r, "handback");
                yield new AgentOutcome(AgentStatus.BLOCKED, null, null, null, text(node, "handback"),
                        r.sessionId(), null, log);
            }
            default -> throw failed("Result file has no valid status (want \"done\" or \"blocked\")\n" + r.outputTail());
        };
    }

    private static void require(JsonNode node, ClaudeCliRunner.RunResult r, String... fields) {
        List<String> missing = Arrays.stream(fields).filter(f -> {
            String v = text(node, f);
            return v == null || v.isBlank();
        }).toList();
        if (!missing.isEmpty()) {
            throw failed("Result file is missing " + String.join(", ", missing) + " for status \""
                    + node.path("status").asText() + "\"\n" + r.outputTail());
        }
    }

    /**
     * Reads the agent-written result file: a regular file (symlinks are not followed), with a single link (no
     * hardlink to a file elsewhere), not owned by {@code forbiddenOwner} when set, and capped in size. The agent's
     * process group is already dead here, so nothing can swap the file between these checks and the read.
     */
    static String readResult(ClaudeCliRunner.RunResult r, String forbiddenOwner) {
        Path file = r.resultFile();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw failed("Claude exited 0 without writing a result file\n" + r.outputTail());
        }
        try {
            if (((Number) Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() != 1) {
                throw failed("Result file has more than one hard link");
            }
            if (forbiddenOwner != null && forbiddenOwner.equals(Files.getOwner(file, LinkOption.NOFOLLOW_LINKS).getName())) {
                throw failed("Result file is owned by " + forbiddenOwner + ", not the agent");
            }
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = in.readNBytes(MAX_RESULT_BYTES + 1);
                if (bytes.length > MAX_RESULT_BYTES) {
                    throw failed("Result file is larger than " + MAX_RESULT_BYTES + " bytes");
                }
                return new String(bytes, StandardCharsets.UTF_8);
            }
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
