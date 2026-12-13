package dev.mikeciav.wisp.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.mikeciav.wisp.model.AgentRequest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class ClaudeCliRunnerTest {

    private static final String PROMPT = "Fix issue #7.\nIt has \"quotes\" and $DOLLARS in it.\n";

    /** Variables the fake's own /bin/sh adds to the env it passes on; Wisp does not set them. */
    private static final Set<String> SHELL_ADDED = Set.of("PWD", "SHLVL", "_", "OLDPWD");

    @TempDir
    Path tmp;

    private AgentTestSupport runDone() throws IOException {
        AgentTestSupport s = new AgentTestSupport(tmp, "done.sh");
        s.runner().run(new AgentRequest("mike", s.worktree.toString(), PROMPT, 0.9), ev -> {});
        return s;
    }

    @Test
    void envIsScrubbed() throws IOException {
        AgentTestSupport s = runDone();

        Map<String, String> env = new TreeMap<>();
        for (String line : Files.readAllLines(s.worktree.resolve("env.txt"))) {
            int eq = line.indexOf('=');
            if (eq > 0 && !SHELL_ADDED.contains(line.substring(0, eq))) {
                env.put(line.substring(0, eq), line.substring(eq + 1));
            }
        }
        assertThat(env.keySet()).containsExactlyInAnyOrder(
                "PATH", "HOME", "CLAUDE_CODE_OAUTH_TOKEN", "WISP_RESULT", "DISABLE_AUTOUPDATER");
        assertThat(env).containsEntry("PATH", "/usr/local/bin:/usr/bin:/bin")
                .containsEntry("HOME", tmp.resolve("homes/mike").toString())
                .containsEntry("CLAUDE_CODE_OAUTH_TOKEN", AgentTestSupport.CLAUDE_TOKEN)
                .containsEntry("DISABLE_AUTOUPDATER", "1");
        Path result = Path.of(env.get("WISP_RESULT"));
        assertThat(result.getFileName().toString()).matches("result-[0-9a-f-]{36}\\.json");
        assertThat(result.startsWith(s.worktree)).isFalse();
        assertThat(Files.readString(s.worktree.resolve("env.txt"))).doesNotContain(AgentTestSupport.GITHUB_TOKEN);
    }

    @Test
    void promptGoesToStdinNotArgs() throws IOException {
        AgentTestSupport s = runDone();

        assertThat(s.worktree.resolve("stdin.txt")).hasContent(PROMPT);
        assertThat(Files.readAllLines(s.worktree.resolve("args.txt")))
                .containsExactly("-p", "--output-format", "stream-json", "--verbose", "--dangerously-skip-permissions");
    }

    @Test
    void streamLogIsTeedOutsideTheWorktree() throws IOException {
        AgentTestSupport s = new AgentTestSupport(tmp, "done.sh");
        List<StreamEvent> seen = new ArrayList<>();
        ClaudeCliRunner.RunResult r = s.runner().run(new AgentRequest("mike", s.worktree.toString(), PROMPT, 0.9), seen::add);

        assertThat(r.exit()).isZero();
        assertThat(r.sessionId()).isEqualTo("sess-done");
        assertThat(r.pausedForUsage()).isFalse();
        assertThat(r.lastUsage().fiveHour()).isEqualTo(0.2);
        assertThat(r.streamLog().startsWith(s.worktree)).isFalse();
        assertThat(Files.readAllLines(r.streamLog())).hasSize(4);
        assertThat(seen).hasSize(4).first().isEqualTo(new StreamEvent.Init("sess-done"));
        assertThat(s.tracker.latest("mike")).hasValueSatisfying(u -> assertThat(u.fiveHour()).isEqualTo(0.2));
    }

    @Test
    void runDirIsTraverseOnlyAndStreamLogPrivate() throws IOException {
        AgentTestSupport s = new AgentTestSupport(tmp, "done.sh");
        ClaudeCliRunner.RunResult r = s.runner().run(new AgentRequest("mike", s.worktree.toString(), PROMPT, 0.9), ev -> {});

        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(r.streamLog().getParent()))).isEqualTo("rwx--x--x");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(r.streamLog().getParent().getParent())))
                .isEqualTo("rwx--x--x");
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(r.streamLog()))).isEqualTo("rw-------");
    }

    @Test
    void setprivWrapsCommandAndReplacesEnv() {
        ProcessBuilder pb = new SetprivSandbox(null).wrap(List.of("claude", "-p"), tmp, Map.of("PATH", "/bin", "HOME", "/h"));

        assertThat(pb.command()).containsExactly(
                "setpriv", "--reuid=agent", "--regid=agent", "--init-groups", "--no-new-privs", "--", "claude", "-p");
        assertThat(pb.environment()).isEqualTo(Map.of("PATH", "/bin", "HOME", "/h"));
        assertThat(pb.directory()).isEqualTo(tmp.toFile());
    }

    @Test
    void setsidIsOutermostWhenAvailable() {
        SetprivSandbox setpriv = new SetprivSandbox("/usr/bin/setsid");
        assertThat(setpriv.ownProcessGroup()).isTrue();
        assertThat(setpriv.wrap(List.of("claude"), tmp, Map.of()).command()).containsExactly("/usr/bin/setsid",
                "setpriv", "--reuid=agent", "--regid=agent", "--init-groups", "--no-new-privs", "--", "claude");

        NoSandbox none = new NoSandbox("/usr/bin/setsid");
        assertThat(none.ownProcessGroup()).isTrue();
        assertThat(none.wrap(List.of("claude"), tmp, Map.of()).command()).containsExactly("/usr/bin/setsid", "claude");
        assertThat(new NoSandbox(null).ownProcessGroup()).isFalse();
    }

    @Test
    void noSandboxRunsCommandAsIsWithReplacedEnv() {
        ProcessBuilder pb = new NoSandbox(null).wrap(List.of("claude", "-p"), tmp, Map.of("PATH", "/bin"));

        assertThat(pb.command()).containsExactly("claude", "-p");
        assertThat(pb.environment()).isEqualTo(Map.of("PATH", "/bin"));
    }

    @Test
    @EnabledOnOs(OS.LINUX) // setsid and /proc
    void setsidKeepsThePidAndMakesItTheGroupLeader() throws Exception {
        String setsid = Sandbox.findSetsid();
        assertThat(setsid).isNotNull();
        Process p = new NoSandbox(setsid).wrap(List.of("/bin/sh", "-c", "echo $$; cut -d' ' -f5 /proc/$$/stat"),
                tmp, Map.of("PATH", "/usr/bin:/bin")).start();
        List<String> out = new String(p.getInputStream().readAllBytes()).lines().toList();
        p.waitFor();

        assertThat(out).containsExactly(String.valueOf(p.pid()), String.valueOf(p.pid()));
    }

    @Test
    void setprivRefusesToStartWithoutSetsidOrKill() {
        Map<String, String> all = Map.of("setsid", "/usr/bin/setsid", "kill", "/usr/bin/kill");

        assertThat(Sandbox.forMode("setpriv", all::get)).isInstanceOf(SetprivSandbox.class)
                .satisfies(sb -> assertThat(sb.ownProcessGroup()).isTrue());
        assertThatThrownBy(() -> Sandbox.forMode("setpriv", Map.of("kill", "/usr/bin/kill")::get))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("needs setsid on the PATH");
        assertThatThrownBy(() -> Sandbox.forMode("setpriv", Map.<String, String>of()::get))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("needs setsid and kill");
    }

    @Test
    void noSandboxFallsBackWithoutSetsid() {
        assertThat(Sandbox.forMode("none", Map.<String, String>of()::get).ownProcessGroup()).isFalse();
        assertThat(Sandbox.forMode("none", Map.of("setsid", "/usr/bin/setsid")::get).ownProcessGroup()).isTrue();
    }

    @Test
    void sweepWarnsOnKillFailuresExceptAnEmptyGroup() {
        var warn = ClaudeCliRunner.Warn.UNLESS_NO_SUCH_PROCESS;
        assertThat(ClaudeCliRunner.shouldWarn(warn, "/usr/bin/kill: (-4242): No such process")).isFalse();
        assertThat(ClaudeCliRunner.shouldWarn(warn, "kill: -4242: No such process")).isFalse();
        assertThat(ClaudeCliRunner.shouldWarn(warn, "kill: (-4242): Operation not permitted")).isTrue();
        assertThat(ClaudeCliRunner.shouldWarn(warn, "")).isTrue();
    }
}
