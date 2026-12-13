package dev.mikeciav.wisp.agent;

import dev.mikeciav.wisp.config.AccountProperties;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** Builds a runner around a fake Claude CLI script (a name in fake-claude/ or an absolute path), with NoSandbox and real token files under {@code tmp}. */
final class AgentTestSupport {

    static final String GITHUB_TOKEN = "ghp_agenttest_github_1234";
    static final String CLAUDE_TOKEN = "sk-ant-oat-agenttest-5678";

    final WispProperties props;
    final AccountRegistry accounts;
    final UsageTracker tracker = new UsageTracker();
    final Path worktree;

    AgentTestSupport(Path tmp, String fake) throws IOException {
        this(tmp, fake, null);
    }

    AgentTestSupport(Path tmp, String fake, Duration runTimeout) throws IOException {
        Files.writeString(tmp.resolve("gh"), GITHUB_TOKEN + "\n");
        Files.writeString(tmp.resolve("claude"), CLAUDE_TOKEN + "\n");
        AccountProperties account = new AccountProperties(tmp.resolve("gh"), tmp.resolve("claude"), "topic",
                List.of("acme/app"), null);
        Path script = fake.startsWith("/") ? Path.of(fake) : Path.of("src/test/resources/fake-claude", fake);
        String binary = script.toAbsolutePath().toString();
        props = new WispProperties(null, Map.of("mike", account),
                new WispProperties.Agent(2, runTimeout, null, 0.9, true, "none", binary), null, null,
                new WispProperties.Paths(tmp.resolve("repos"), tmp.resolve("work"), tmp.resolve("homes")));
        accounts = new AccountRegistry(props);
        worktree = tmp.resolve("work/acme/app/7");
        Files.createDirectories(worktree);
    }

    ClaudeCliRunner runner() {
        return runner(ClaudeCliRunner.DEFAULT_SIGINT_GRACE);
    }

    ClaudeCliRunner runner(Duration sigintGrace) {
        return new ClaudeCliRunner(props, accounts, tracker, new NoSandbox(), Clock.systemUTC(), Duration.ofMillis(200),
                sigintGrace);
    }

    /** Writes an executable fake CLI script under {@code dir} and returns its absolute path. */
    static String script(Path dir, String name, String body) throws IOException {
        Path file = dir.resolve(name);
        Files.writeString(file, "#!/bin/sh\ncat > /dev/null\n" + body);
        file.toFile().setExecutable(true);
        return file.toAbsolutePath().toString();
    }

    /** True once the process with the pid stored in {@code pidFile} is gone, polling for up to 5s. */
    static boolean deadWithin5s(Path pidFile) throws IOException, InterruptedException {
        long pid = Long.parseLong(Files.readString(pidFile).strip());
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true)) {
                return true;
            }
            Thread.sleep(50);
        }
        return false;
    }
}
