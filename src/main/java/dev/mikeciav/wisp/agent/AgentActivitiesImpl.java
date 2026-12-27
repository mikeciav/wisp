package dev.mikeciav.wisp.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.model.AgentOutcome;
import dev.mikeciav.wisp.model.AgentRequest;
import dev.mikeciav.wisp.model.AgentStatus;
import dev.mikeciav.wisp.safety.SecretLeak;
import dev.mikeciav.wisp.safety.SecretScanner;
import io.temporal.activity.Activity;
import io.temporal.activity.ActivityExecutionContext;
import io.temporal.client.ActivityCompletionException;
import io.temporal.failure.ApplicationFailure;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class AgentActivitiesImpl implements AgentActivities {

    private static final Logger log = LoggerFactory.getLogger(AgentActivitiesImpl.class);

    public static final String AGENT_RUN_FAILED = "AgentRunFailed";
    public static final String AGENT_TIMED_OUT = "AgentTimedOut";

    /** A result file is a few short strings; anything bigger is not one. */
    static final int MAX_RESULT_BYTES = 1 << 20;

    private static final String ROOT = "root";

    private static final ObjectMapper JSON = new ObjectMapper();

    private final ClaudeCliRunner runner;
    private final AccountRegistry accounts;

    public static final String SETUP_FAILED = "SetupFailed";
    public static final String SETUP_IO_FAILED = "SetupIOFailed";

    /** A comment on GitHub holds 65,536 characters; a summary stays well under that. */
    static final int MAX_SUMMARY_CHARS = 8_000;
    private static final int MAX_FILES = 50;
    private static final Pattern UUID = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    static final Duration SUMMARY_TIMEOUT = Duration.ofMinutes(5);
    private static final int SUMMARY_TEXT_BLOCKS = 5;
    private static final int MAX_BLOCK_CHARS = 1_000;
    private static final Set<String> EDIT_TOOLS = Set.of("Edit", "Write", "MultiEdit", "NotebookEdit");
    static final String GENERIC_FALLBACK =
            "Progress summary unavailable: Claude could not be resumed and no stream log was readable.";

    private final WispProperties props;

    public AgentActivitiesImpl(ClaudeCliRunner runner, AccountRegistry accounts, WispProperties props) {
        this.runner = runner;
        this.accounts = accounts;
        this.props = props;
    }

    @Override
    public void runSetup(String account, String workspacePath, String command) {
        ActivityExecutionContext ctx = Activity.getExecutionContext();
        AtomicLong ticks = new AtomicLong();
        ClaudeCliRunner.ExecResult r;
        try {
            r = runner.exec(account, Path.of(workspacePath), List.of("sh", "-c", command), "",
                    props.agent().runTimeout(), true, () -> ctx.heartbeat(ticks.incrementAndGet()));
        } catch (UncheckedIOException e) {
            // Not the command's fault (could not start, pipe failed): worth a retry.
            throw ApplicationFailure.newFailure(
                    "Setup could not run: " + runner.redactorFor(account).apply(e.getMessage()), SETUP_IO_FAILED);
        }
        if (r.timedOut()) {
            throw setupFailed("Setup timed out after " + props.agent().runTimeout() + "\n" + r.outputTail());
        }
        if (r.exit() != 0) {
            throw setupFailed("Setup exited with code " + r.exit() + "\n" + r.outputTail());
        }
    }

    @Override
    public String summarizeProgress(String account, String workspacePath, String sessionId, String streamLogPath) {
        ClaudeCliRunner.Redactor redactor = runner.redactorFor(account);
        try {
            String text = null;
            if (sessionId != null && UUID.matcher(sessionId).matches()) {
                try {
                    ActivityExecutionContext ctx = Activity.getExecutionContext();
                    AtomicLong ticks = new AtomicLong();
                    ClaudeCliRunner.ExecResult r = runner.exec(account, Path.of(workspacePath),
                            List.of(props.agent().claudeBinary(), "--resume", sessionId, "-p", "--max-turns", "1",
                                    "--output-format", "json"),
                            summarizePrompt(), SUMMARY_TIMEOUT, false, () -> ctx.heartbeat(ticks.incrementAndGet()));
                    if (r.exit() == 0 && !r.timedOut()) {
                        text = resultText(r.stdout());
                    }
                } catch (ActivityCompletionException e) {
                    throw e;
                } catch (IllegalStateException e) {
                    if (e.getCause() instanceof InterruptedException) {
                        // The interrupt flag is already restored; don't turn it into a fallback.
                        throw e;
                    }
                } catch (RuntimeException | IOException e) {
                    // Falls through to the stream-log fallback.
                }
            }
            if (text == null) {
                text = fallbackSummary(workspacePath, streamLogPath);
            }
            return cap(redactor.apply(text));
        } finally {
            deleteRunDirForStreamLog(streamLogPath);
        }
    }

    @Override
    public void cleanupRunLog(String streamLogPath) {
        deleteRunDirForStreamLog(streamLogPath);
    }

    private void deleteRunDirForStreamLog(String streamLogPath) {
        if (streamLogPath == null || streamLogPath.isBlank()) {
            return;
        }
        try {
            Path runsDir = props.paths().work().toAbsolutePath().normalize().resolveSibling("runs");
            Path runDir = Path.of(streamLogPath).toAbsolutePath().normalize().getParent();
            if (runDir != null && runsDir.equals(runDir.getParent())) {
                ClaudeCliRunner.deleteTree(runDir);
            }
        } catch (RuntimeException e) {
            log.warn("Could not delete run directory for stream log {}: {}", streamLogPath, e.toString());
        }
    }

    private static String cap(String text) {
        return text.length() <= MAX_SUMMARY_CHARS ? text : text.substring(0, MAX_SUMMARY_CHARS - 3) + "...";
    }

    private static String summarizePrompt() throws IOException {
        try (InputStream in = AgentActivitiesImpl.class.getResourceAsStream("/prompts/summarize.md")) {
            if (in == null) {
                throw new IOException("prompts/summarize.md is missing from the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The {@code result} of the CLI's JSON output, or null when it is not JSON or blank. */
    private static String resultText(String stdout) {
        try {
            JsonNode node = JSON.readTree(stdout);
            if (node == null || node.path("is_error").asBoolean(false)
                    || !"success".equals(node.path("subtype").asText("success"))) {
                return null;
            }
            String result = text(node, "result");
            return result == null || result.isBlank() ? null : result.strip();
        } catch (IOException e) {
            return null;
        }
    }

    /** Files touched and the last assistant text blocks, from the stream log. Never throws. */
    static String fallbackSummary(String workspacePath, String streamLogPath) {
        if (streamLogPath == null || streamLogPath.isBlank()) {
            return GENERIC_FALLBACK;
        }
        Path worktree = Path.of(workspacePath).toAbsolutePath().normalize();
        Set<String> files = new LinkedHashSet<>();
        Deque<String> texts = new ArrayDeque<>();
        try (BufferedReader in = Files.newBufferedReader(Path.of(streamLogPath), StandardCharsets.UTF_8)) {
            String line;
            while ((line = in.readLine()) != null) {
                collect(line, worktree, files, texts);
            }
        } catch (IOException | RuntimeException e) {
            return GENERIC_FALLBACK;
        }
        if (files.isEmpty() && texts.isEmpty()) {
            return GENERIC_FALLBACK;
        }
        String out = "Claude could not be resumed to write a summary. From the session log:\n";
        if (!files.isEmpty()) {
            String list = String.join("\n", files.stream().limit(MAX_FILES).map(f -> "- `" + f + "`").toList());
            if (files.size() > MAX_FILES) {
                list += "\n- ...and " + (files.size() - MAX_FILES) + " more";
            }
            out += "\n**Files touched:**\n" + list + "\n";
        }
        if (!texts.isEmpty()) {
            out += "\n**Last messages:**\n" + String.join("\n\n", texts.stream().map(t -> "> " + t.replace("\n", "\n> ")).toList());
        }
        return out.strip();
    }

    private static void collect(String line, Path worktree, Set<String> files, Deque<String> texts) {
        JsonNode node;
        try {
            node = JSON.readTree(line);
        } catch (IOException e) {
            return;
        }
        if (node == null || !"assistant".equals(node.path("type").asText())) {
            return;
        }
        for (JsonNode block : node.path("message").path("content")) {
            String type = block.path("type").asText();
            if ("tool_use".equals(type) && EDIT_TOOLS.contains(block.path("name").asText())) {
                JsonNode in = block.path("input");
                String file = in.path("file_path").asText(in.path("notebook_path").asText(""));
                if (!file.isBlank()) {
                    files.add(relativeTo(worktree, file));
                }
            } else if ("text".equals(type) && !block.path("text").asText("").isBlank()) {
                String t = block.path("text").asText().strip();
                texts.addLast(t.length() <= MAX_BLOCK_CHARS ? t : t.substring(0, MAX_BLOCK_CHARS) + "...");
                if (texts.size() > SUMMARY_TEXT_BLOCKS) {
                    texts.removeFirst();
                }
            }
        }
    }

    private static String relativeTo(Path worktree, String file) {
        try {
            Path p = Path.of(file).normalize();
            return p.isAbsolute() && p.startsWith(worktree) ? worktree.relativize(p).toString() : file;
        } catch (RuntimeException e) {
            return file;
        }
    }

    private static ApplicationFailure setupFailed(String message) {
        return ApplicationFailure.newNonRetryableFailure(message, SETUP_FAILED);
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
        boolean keepStreamLog = false;
        try {
            AgentOutcome out = outcome(req, r);
            keepStreamLog = out.status() == AgentStatus.PAUSED;
            return out;
        } finally {
            Path target = keepStreamLog ? r.resultFile().getParent() : r.streamLog().getParent();
            try {
                ClaudeCliRunner.deleteTree(target);
            } catch (RuntimeException e) {
                log.warn("Could not delete {}: {}", target, e.toString());
            }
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
                    r.lastUsage().knownResetsAt(req.usagePauseAt()), log);
        }
        if (r.timedOut()) {
            // Not retryable: a rerun would just burn another run-timeout.
            throw ApplicationFailure.newNonRetryableFailure(
                    "Agent run timed out after " + props.agent().runTimeout() + "\n" + r.outputTail(), AGENT_TIMED_OUT);
        }
        if (r.exit() != 0) {
            throw failed("Claude exited with code " + r.exit() + "\n" + r.outputTail());
        }
        return parse(r, log);
    }

    private AgentOutcome parse(ClaudeCliRunner.RunResult r, String log) {
        String json = readResult(r, runner.runsAsAgent() ? ROOT : null);
        SecretScanner scanner = new SecretScanner(accounts.namedSecretValues());
        List<String> leaked = scanner.leakedNames(json);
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
        String summary = text(node, "summary");
        String prTitle = text(node, "prTitle");
        String commitMessage = text(node, "commitMessage");
        String handback = text(node, "handback");
        scanDecodedFields(scanner, summary, prTitle, commitMessage, handback);
        return switch (node.path("status").asText("")) {
            case "done" -> {
                require(node, r, "summary", "prTitle", "commitMessage");
                yield new AgentOutcome(AgentStatus.DONE, summary, prTitle, commitMessage, null, r.sessionId(), null,
                        log);
            }
            case "blocked" -> {
                require(node, r, "handback");
                yield new AgentOutcome(AgentStatus.BLOCKED, null, null, commitMessage, handback,
                        r.sessionId(), null, log);
            }
            default -> throw failed("Result file has no valid status (want \"done\" or \"blocked\")\n" + r.outputTail());
        };
    }

    private static void scanDecodedFields(SecretScanner scanner, String... fields) {
        Set<String> leaked = new LinkedHashSet<>();
        for (String field : fields) {
            if (field != null) {
                leaked.addAll(scanner.leakedNames(field));
            }
        }
        if (!leaked.isEmpty()) {
            throw SecretLeak.of(List.copyOf(leaked));
        }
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
