package dev.mikeciav.wisp.agent;

import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.model.AgentRequest;
import dev.mikeciav.wisp.model.UsageSnapshot;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Runs the Claude CLI on a worktree inside the sandbox. The prompt goes in on stdin and the token in the
 * environment, never in argv. Every stdout line is redacted and teed to a per-run stream log outside the worktree.
 *
 * <p>When the sandbox gives the CLI its own process group, every signal goes to the whole group, and the group
 * is SIGKILLed once more after the CLI exits for any reason. Nothing the agent started (background jobs, MCP
 * servers) is still running when this returns. Without setsid (macOS dev) it falls back to the pid plus its
 * live descendants.
 */
@Component
public class ClaudeCliRunner {

    /**
     * {@code lastUsage} is the latest usage snapshot, or, once paused, the snapshot that triggered the pause.
     * {@code timedOut} is true when run-timeout killed it. {@code outputTail} is the redacted end of stderr and stdout, for failure messages.
     */
    public record RunResult(
            int exit,
            String sessionId,
            UsageSnapshot lastUsage,
            boolean pausedForUsage,
            boolean timedOut,
            Path resultFile,
            Path streamLog,
            String outputTail) {}

    static final String AGENT_PATH = "/usr/local/bin:/usr/bin:/bin";
    static final int TAIL_CHARS = 4_000;
    static final Duration DEFAULT_SIGINT_GRACE = Duration.ofSeconds(20);
    private static final String AGENT_GROUP = "agent";
    private static final Duration DEFAULT_TICK = Duration.ofSeconds(30);
    private static final Duration DRAIN_GRACE = Duration.ofSeconds(10);
    private static final Duration EXIT_AFTER_KILL = Duration.ofSeconds(5);
    private static final Logger log = LoggerFactory.getLogger(ClaudeCliRunner.class);

    /** Blocking pipe work gets virtual threads, off the common pool. */
    private static final ExecutorService THREADS = Executors.newVirtualThreadPerTaskExecutor();

    private final WispProperties props;
    private final AccountRegistry accounts;
    private final UsageTracker tracker;
    private final Sandbox sandbox;
    private final Clock clock;
    private final Duration tick;
    private final Duration sigintGrace;

    @Autowired
    public ClaudeCliRunner(WispProperties props, AccountRegistry accounts, UsageTracker tracker) {
        this(props, accounts, tracker, Sandbox.forMode(props.agent().sandbox()), Clock.systemUTC(), DEFAULT_TICK,
                DEFAULT_SIGINT_GRACE);
    }

    ClaudeCliRunner(WispProperties props, AccountRegistry accounts, UsageTracker tracker, Sandbox sandbox,
            Clock clock, Duration tick, Duration sigintGrace) {
        this.props = props;
        this.accounts = accounts;
        this.tracker = tracker;
        this.sandbox = sandbox;
        this.clock = clock;
        this.tick = tick;
        this.sigintGrace = sigintGrace;
    }

    static List<String> command(String claudeBinary) {
        return List.of(claudeBinary, "-p", "--output-format", "stream-json", "--verbose",
                "--dangerously-skip-permissions");
    }

    /** True when the CLI runs as the {@code agent} user, so its files must never be root-owned. */
    boolean runsAsAgent() {
        return sandbox instanceof SetprivSandbox;
    }

    /** The whole agent environment: nothing is inherited from Wisp. {@code resultFile} null leaves out WISP_RESULT. */
    Map<String, String> agentEnv(String account, String claudeToken, Path resultFile) {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", AGENT_PATH);
        env.put("HOME", props.paths().agentHomes().resolve(account).toString());
        env.put("CLAUDE_CODE_OAUTH_TOKEN", claudeToken);
        if (resultFile != null) {
            env.put("WISP_RESULT", resultFile.toString());
        }
        env.put("DISABLE_AUTOUPDATER", "1");
        return env;
    }

    public RunResult run(AgentRequest req, Consumer<StreamEvent> onEvent) {
        return run(req, onEvent, () -> {});
    }

    /**
     * Runs the agent to completion. {@code onEvent} sees every stream event and {@code onTick} runs on a timer
     * while the process lives; if either throws, the process group is killed and the exception is rethrown here.
     */
    public RunResult run(AgentRequest req, Consumer<StreamEvent> onEvent, Runnable onTick) {
        Path workDir = Path.of(req.workspacePath()).toAbsolutePath().normalize();
        Path runDir = props.paths().work().toAbsolutePath().normalize().resolveSibling("runs")
                .resolve(UUID.randomUUID().toString());
        if (runDir.startsWith(workDir)) {
            throw new IllegalArgumentException("Run directory would be inside the worktree: " + workDir);
        }
        Path resultDir = runDir.resolve("result");
        Path resultFile = resultDir.resolve("result-" + UUID.randomUUID() + ".json");
        Path streamLog = runDir.resolve("stream.jsonl");
        boolean returned = false;
        try {
            Path runsDir = runDir.getParent();
            if (!Files.isDirectory(runsDir)) {
                Files.createDirectories(runsDir);
                // Like each run dir: traversable, not listable, by the agent.
                Files.setPosixFilePermissions(runsDir, PosixFilePermissions.fromString("rwx--x--x"));
            }
            Files.createDirectory(runDir);
            // Traversable but not listable by the agent; the stream log is Wisp's alone.
            Files.setPosixFilePermissions(runDir, PosixFilePermissions.fromString("rwx--x--x"));
            Files.createFile(streamLog, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.createDirectory(resultDir);
            if (runsAsAgent()) {
                shareWithAgent(resultDir);
            }
            String token = accounts.claudeToken(req.account());
            Redactor redactor = redactorFor(req.account());
            ProcessBuilder pb = sandbox.wrap(command(props.agent().claudeBinary()), workDir,
                    agentEnv(req.account(), token, resultFile));
            Process p;
            try {
                p = pb.start();
            } catch (IOException e) {
                throw new UncheckedIOException("Could not start the Claude CLI: " + redactor.apply(e.getMessage()), e);
            }
            RunResult result = superviseAgent(p, req, onEvent, onTick, redactor, resultFile, streamLog);
            returned = true;
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not prepare the run directory " + runDir, e);
        } finally {
            if (!returned) {
                try {
                    deleteTree(runDir);
                } catch (RuntimeException e) {
                    log.warn("Could not delete run directory {}: {}", runDir, e.toString());
                }
            }
        }
    }

    /** The redacted outcome of {@link #exec}: {@code stdout} is capped at {@link #MAX_STDOUT_CHARS}. */
    public record ExecResult(int exit, boolean timedOut, String stdout, String outputTail) {}

    static final int MAX_STDOUT_CHARS = 1 << 20;

    /** A redactor for the account's Claude token and every named secret. */
    Redactor redactorFor(String account) {
        List<String> secrets = new ArrayList<>(accounts.namedSecretValues().values());
        secrets.add(accounts.claudeToken(account));
        return new Redactor(secrets);
    }

    /**
     * Runs {@code command} in {@code workDir} through the sandbox with the agent environment (no WISP_RESULT),
     * {@code stdin} on its standard input and an optional {@code timeout}. Same process-group kill and sweep as
     * {@link #run}: on timeout, or when {@code onTick} throws (e.g. cancellation), the group is killed. With
     * {@code mergeStderr} the two streams are one, and {@code outputTail} is the last 4,000 chars of it.
     */
    public ExecResult exec(String account, Path workDir, List<String> command, String stdin, Duration timeout,
            boolean mergeStderr, Runnable onTick) {
        String token = accounts.claudeToken(account);
        Redactor redactor = redactorFor(account);
        ProcessBuilder pb = sandbox.wrap(command, workDir.toAbsolutePath().normalize(), agentEnv(account, token, null));
        pb.redirectErrorStream(mergeStderr);
        Process p;
        try {
            p = pb.start();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not start the command: " + redactor.apply(e.getMessage()), e);
        }
        State state = new State();
        StringBuilder stdout = new StringBuilder();
        Supervised s;
        try {
            s = supervise(p, stdin, state, redactor, line -> {
                synchronized (stdout) {
                    if (stdout.length() < MAX_STDOUT_CHARS) {
                        stdout.append(line).append('\n');
                    }
                }
            }, onTick, timeout, mergeStderr);
        } catch (IOException e) {
            throw new UncheckedIOException("Supervising the command failed", e);
        }
        synchronized (stdout) {
            return new ExecResult(p.exitValue(), s.timedOut(), stdout.toString(), s.tail());
        }
    }

    private RunResult superviseAgent(Process p, AgentRequest req, Consumer<StreamEvent> onEvent, Runnable onTick,
            Redactor redactor, Path resultFile, Path streamLog) throws IOException {
        State state = new State();
        Supervised s;
        try (Writer logFile = Files.newBufferedWriter(streamLog, StandardCharsets.UTF_8)) {
            s = supervise(p, req.prompt(), state, redactor, safe -> write(logFile, safe), onTick,
                    props.agent().runTimeout(), false,
                    raw -> handle(StreamJsonParser.parse(raw, clock.instant()), p, req, onEvent, state));
        }
        return new RunResult(p.exitValue(), state.sessionId, state.lastUsage, state.paused.get(), s.timedOut(), resultFile,
                streamLog, s.tail());
    }

    private record Supervised(boolean timedOut, String tail) {}

    private Supervised supervise(Process p, String stdin, State state, Redactor redactor, Consumer<String> onSafeLine,
            Runnable onTick, Duration timeout, boolean merged) throws IOException {
        return supervise(p, stdin, state, redactor, onSafeLine, onTick, timeout, merged, raw -> {});
    }

    /**
     * Feeds stdin, drains both pipes, and waits. Each stdout line is redacted, then given to {@code onSafeLine}
     * and the tail; {@code onRawLine} sees it unredacted (for parsing). Callback failures kill the process group
     * and are rethrown after it is gone.
     */
    private Supervised supervise(Process p, String stdin, State state, Redactor redactor, Consumer<String> onSafeLine,
            Runnable onTick, Duration timeout, boolean merged, Consumer<String> onRawLine) throws IOException {
        Tail stdoutTail = new Tail(merged ? TAIL_CHARS : TAIL_CHARS / 2);
        Tail stderrTail = new Tail(TAIL_CHARS / 2);
        // Elapsed-time comparison: no absolute deadline, so nothing to overflow and "no timeout" is just null.
        long startNanos = System.nanoTime();
        boolean timedOut = false;

        THREADS.submit(() -> writePrompt(p, stdin));
        Future<?> stderr = THREADS.submit(() -> drain(p.getErrorStream(), state, line -> stderrTail.append(redactor.apply(line))));
        Future<?> stdout = THREADS.submit(() -> drain(p.getInputStream(), state, line -> {
            String safe = redactor.apply(line);
            onSafeLine.accept(safe);
            stdoutTail.append(safe);
            onRawLine.accept(line);
        }));

        try {
            while (!p.waitFor(tick.toMillis(), TimeUnit.MILLISECONDS)) {
                if (timeout != null && System.nanoTime() - startNanos > timeout.toNanos()) {
                    timedOut = true;
                    kill(p);
                } else if (state.failure.get() == null) {
                    onTick.run();
                } else {
                    // A drain or callback failed and stopped reading: don't leave the CLI blocked on a pipe.
                    kill(p);
                }
            }
        } catch (InterruptedException e) {
            kill(p);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for the command", e);
        } catch (RuntimeException e) {
            kill(p);
            throw e;
        } finally {
            awaitExit(p);
            sweep(p);
        }
        finishDraining(p, state, stdout, stderr);
        RuntimeException failure = state.failure.get();
        if (failure != null) {
            throw failure;
        }
        String tail = merged ? stdoutTail.text() : "stderr: " + stderrTail.text() + "\nstdout: " + stdoutTail.text();
        return new Supervised(timedOut, tail);
    }

    private void handle(StreamEvent ev, Process p, AgentRequest req, Consumer<StreamEvent> onEvent, State state) {
        if (ev instanceof StreamEvent.Init init && init.sessionId() != null) {
            state.sessionId = init.sessionId();
        } else if (ev instanceof StreamEvent.RateLimit rl) {
            tracker.record(req.account(), rl.usage());
            // Once paused, lastUsage stays the triggering snapshot so resumeAt comes from it.
            if (!state.paused.get()) {
                state.lastUsage = rl.usage();
                if (rl.usage().over(req.usagePauseAt())) {
                    state.paused.set(true);
                    interrupt(p);
                }
            }
        }
        if (state.failure.get() != null) {
            return;
        }
        try {
            onEvent.accept(ev);
        } catch (RuntimeException e) {
            state.failure.compareAndSet(null, e);
            kill(p);
        }
    }

    /** SIGINT lets the CLI save its session; if it is still alive after the grace period it is killed. */
    private void interrupt(Process p) {
        signal(p, "INT", Warn.ALWAYS);
        THREADS.submit(() -> {
            if (!p.waitFor(sigintGrace.toMillis(), TimeUnit.MILLISECONDS)) {
                kill(p);
            }
            return null;
        });
    }

    /** SIGKILLs the CLI and everything in its process group (or its live descendants, without setsid). */
    private void kill(Process p) {
        if (sandbox.ownProcessGroup()) {
            signal(p, "KILL", p.isAlive() ? Warn.ALWAYS : Warn.NEVER);
        }
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        p.destroyForcibly();
    }

    /**
     * After the CLI has exited, kills whatever is left of its process group. An already-empty group ("no such
     * process") is the normal case and isn't logged; any other failure is.
     */
    private void sweep(Process p) {
        if (sandbox.ownProcessGroup()) {
            signal(p, "KILL", Warn.UNLESS_NO_SUCH_PROCESS);
        } else {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
        }
    }

    enum Warn { ALWAYS, UNLESS_NO_SUCH_PROCESS, NEVER }

    /** Sends a signal with the kill binary, to the process group when there is one. Logs failures, no secrets. */
    private void signal(Process p, String sig, Warn warn) {
        String target = sandbox.ownProcessGroup() ? "-" + p.pid() : String.valueOf(p.pid());
        try {
            Process kill = new ProcessBuilder("kill", "-" + sig, "--", target).redirectErrorStream(true).start();
            // kill prints at most a line about the pid; read it so a failure can be told apart from ESRCH.
            String output = new String(kill.getInputStream().readNBytes(1_000), StandardCharsets.UTF_8).strip();
            if (!kill.waitFor(5, TimeUnit.SECONDS)) {
                kill.destroyForcibly();
                if (warn != Warn.NEVER) {
                    log.warn("kill -{} {} timed out", sig, target);
                }
            } else if (kill.exitValue() != 0 && shouldWarn(warn, output)) {
                log.warn("kill -{} {} failed with exit {}: {}", sig, target, kill.exitValue(), output);
            }
        } catch (IOException e) {
            if (warn != Warn.NEVER) {
                log.warn("kill -{} {} could not run: {}", sig, target, e.getMessage());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static boolean shouldWarn(Warn warn, String killOutput) {
        return switch (warn) {
            case ALWAYS -> true;
            case NEVER -> false;
            case UNLESS_NO_SUCH_PROCESS -> !killOutput.toLowerCase(Locale.ROOT).contains("no such process");
        };
    }

    private static void awaitExit(Process p) {
        try {
            p.waitFor(EXIT_AFTER_KILL.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Waits for the pipes to hit EOF. Something outside the group can still hold a pipe open, so after a grace
     * period the descendants are killed and the pipes closed.
     */
    private static void finishDraining(Process p, State state, Future<?>... drains) {
        if (await(drains, DRAIN_GRACE)) {
            return;
        }
        state.abandoned.set(true);
        p.descendants().forEach(ProcessHandle::destroyForcibly);
        closeQuietly(p.getInputStream());
        closeQuietly(p.getErrorStream());
        await(drains, Duration.ofSeconds(2));
    }

    private static boolean await(Future<?>[] futures, Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        for (Future<?> f : futures) {
            try {
                f.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                return false;
            } catch (ExecutionException e) {
                // Drain tasks record their own failures.
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private static void drain(InputStream in, State state, Consumer<String> onLine) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                onLine.accept(line);
            }
        } catch (IOException e) {
            if (!state.abandoned.get()) {
                state.failure.compareAndSet(null, new UncheckedIOException("Reading Claude CLI output failed", e));
            }
        } catch (UncheckedIOException e) {
            state.failure.compareAndSet(null, e);
        }
    }

    private static void writePrompt(Process p, String prompt) {
        try (OutputStream in = p.getOutputStream()) {
            in.write(prompt.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            // The CLI exited before reading all of stdin; its exit code tells the story.
        }
    }

    private static void write(Writer logFile, String line) {
        try {
            logFile.write(line);
            logFile.write('\n');
            logFile.flush();
        } catch (IOException e) {
            throw new UncheckedIOException("Writing the stream log failed", e);
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException e) {
            // Nothing more to do.
        }
    }

    /** Lets the agent user write the result file: group agent, mode 0770. */
    private static void shareWithAgent(Path dir) throws IOException {
        GroupPrincipal group = dir.getFileSystem().getUserPrincipalLookupService().lookupPrincipalByGroupName(AGENT_GROUP);
        Files.getFileAttributeView(dir, PosixFileAttributeView.class).setGroup(group);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwx---"));
    }

    static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static final class State {
        volatile String sessionId;
        volatile UsageSnapshot lastUsage;
        final AtomicBoolean paused = new AtomicBoolean();
        final AtomicBoolean abandoned = new AtomicBoolean();
        final AtomicReference<RuntimeException> failure = new AtomicReference<>();
    }

    /** Replaces known secret values with "***". */
    public static final class Redactor {
        private final List<String> values;

        public Redactor(List<String> values) {
            this.values = values.stream().filter(v -> v != null && v.length() >= AccountRegistry.MIN_SECRET_LENGTH).toList();
        }

        public String apply(String text) {
            if (text == null) {
                return "";
            }
            String out = text;
            for (String v : values) {
                out = out.replace(v, "***");
            }
            return out;
        }
    }

    /** The last {@code max} characters of the lines appended to it. */
    static final class Tail {
        private final int max;
        private final StringBuilder buf = new StringBuilder();

        Tail(int max) {
            this.max = max;
        }

        synchronized void append(String line) {
            buf.append(line).append('\n');
            if (buf.length() > 2 * max) {
                buf.delete(0, buf.length() - max);
            }
        }

        synchronized String text() {
            String s = buf.toString().strip();
            return s.length() <= max ? s : s.substring(s.length() - max);
        }
    }
}
