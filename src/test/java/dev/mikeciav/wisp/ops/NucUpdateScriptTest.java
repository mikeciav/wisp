package dev.mikeciav.wisp.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NucUpdateScriptTest {

    private static final Path SCRIPT = Path.of("deploy/nuc-update.sh").toAbsolutePath();

    @TempDir
    Path tmp;

    @Test
    void noOpWhenUpToDateInitializesStateWithoutCallingDocker() throws Exception {
        Fixture f = new Fixture(tmp);
        Result r = f.run(Map.of());
        assertThat(r.exitCode()).isZero();
        assertThat(f.dockerCalls()).isEmpty();
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(f.headSha());
    }

    @Test
    void skipsWhenOnNonMainBranchOrDirtyWorkingTree() throws Exception {
        Fixture f = new Fixture(tmp);
        f.pushNewOriginCommit("v2");

        f.git("checkout", "-b", "feature/wip");
        Result onBranch = f.run(Map.of());
        assertThat(onBranch.exitCode()).isZero();
        assertThat(onBranch.output()).contains("skipping update");
        assertThat(f.dockerCalls()).isEmpty();

        f.git("checkout", "main");
        Files.writeString(f.repo.resolve("README.md"), "dirty\n");
        Result dirty = f.run(Map.of());
        assertThat(dirty.exitCode()).isZero();
        assertThat(dirty.output()).contains("uncommitted changes");
        assertThat(f.dockerCalls()).isEmpty();
    }

    @Test
    void pullsBuildsDrainsActiveWorkDeploysAndUnpauses() throws Exception {
        Fixture f = new Fixture(tmp);
        String nextSha = f.pushNewOriginCommit("v2");
        // Sequence: poll 1 has 1 active workflow, poll 2 has 0 active workflows + 1 agent process, poll 3 is idle.
        Files.writeString(f.fakeState.resolve("workflow-plan"), "0:1\n0:0\n0:0\n");
        Files.writeString(f.fakeState.resolve("agent-plan"), "0\n1\n");

        Result r = f.run(Map.of());
        assertThat(r.exitCode()).isZero();
        assertThat(f.headSha()).isEqualTo(nextSha);
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(nextSha);

        List<String> calls = f.dockerCalls();
        int pullIdx = calls.indexOf("compose pull --ignore-buildable");
        int buildIdx = calls.indexOf("compose build");
        int pauseIdx = indexContaining(calls, "--pause");
        int upIdx = calls.indexOf("compose up -d");
        int unpauseIdx = indexContaining(calls, "--unpause");
        assertThat(pullIdx).isGreaterThanOrEqualTo(0);
        assertThat(buildIdx).isGreaterThan(pullIdx);
        assertThat(pauseIdx).isGreaterThan(buildIdx);
        assertThat(upIdx).isGreaterThan(pauseIdx);
        assertThat(unpauseIdx).isGreaterThan(upIdx);
    }

    @Test
    void leavesAlreadyPausedSchedulePaused() throws Exception {
        Fixture f = new Fixture(tmp);
        String nextSha = f.pushNewOriginCommit("v2");
        Files.writeString(f.fakeState.resolve("schedule-paused"), "true");

        Result r = f.run(Map.of());
        assertThat(r.exitCode()).isZero();
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(nextSha);
        assertThat(f.dockerCalls()).noneMatch(c -> c.contains("--pause") || c.contains("--unpause"));
        assertThat(f.dockerCalls()).contains("compose up -d");
    }

    @Test
    void pausedAndInReviewWorkflowsDoNotBlockUpdate() throws Exception {
        Fixture f = new Fixture(tmp);
        String nextSha = f.pushNewOriginCommit("v2");
        Files.writeString(f.fakeState.resolve("workflow-plan"), "2:2\n");

        Result r = f.run(Map.of());
        assertThat(r.exitCode()).isZero();
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(nextSha);
        assertThat(f.dockerCalls()).contains("compose up -d");
    }

    @Test
    void retriesAfterFailedBuild() throws Exception {
        Fixture f = new Fixture(tmp);
        String initialSha = f.headSha();
        assertThat(f.run(Map.of()).exitCode()).isZero();
        String nextSha = f.pushNewOriginCommit("v2");

        Files.writeString(f.fakeState.resolve("fail-build"), "1");
        Result failed = f.run(Map.of());
        assertThat(failed.exitCode()).isNotZero();
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(initialSha);
        assertThat(f.dockerCalls()).noneMatch(c -> c.contains("--pause") || c.equals("compose up -d"));

        Files.delete(f.fakeState.resolve("fail-build"));
        Result retry = f.run(Map.of());
        assertThat(retry.exitCode()).isZero();
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(nextSha);
        assertThat(f.dockerCalls()).contains("compose up -d");
    }

    @Test
    void drainTimeoutAbortsWithoutRestartAndUnpausesSchedule() throws Exception {
        Fixture f = new Fixture(tmp);
        f.pushNewOriginCommit("v2");
        Files.writeString(f.fakeState.resolve("workflow-plan"), "0:1\n0:1\n");

        Result r = f.run(Map.of("WISP_UPDATE_DRAIN_TIMEOUT", "0"));
        assertThat(r.exitCode()).isNotZero();
        assertThat(r.output()).contains("drain timed out");
        assertThat(Files.exists(f.stateDir.resolve("deployed-sha"))).isFalse();
        assertThat(f.dockerCalls()).doesNotContain("compose up -d");
        assertThat(indexContaining(f.dockerCalls(), "--unpause"))
                .isGreaterThan(indexContaining(f.dockerCalls(), "--pause"));
    }

    @Test
    void temporalQueryErrorFailsClosedWithoutRestartAndUnpausesSchedule() throws Exception {
        Fixture f = new Fixture(tmp);
        f.pushNewOriginCommit("v2");
        Files.writeString(f.fakeState.resolve("fail-workflow-count"), "1");

        Result r = f.run(Map.of());
        assertThat(r.exitCode()).isNotZero();
        assertThat(r.output()).contains("could not verify idle state");
        assertThat(f.dockerCalls()).doesNotContain("compose up -d");
        assertThat(indexContaining(f.dockerCalls(), "--unpause"))
                .isGreaterThan(indexContaining(f.dockerCalls(), "--pause"));
    }

    private static int indexContaining(List<String> lines, String needle) {
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }

    private record Result(int exitCode, String output) {}

    private static final class Fixture {
        final Path origin;
        final Path repo;
        final Path bin;
        final Path stateDir;
        final Path fakeState;
        final Path dockerLog;

        Fixture(Path root) throws Exception {
            this.origin = root.resolve("origin.git");
            this.repo = root.resolve("repo");
            this.bin = root.resolve("bin");
            this.stateDir = root.resolve("state");
            this.fakeState = root.resolve("fake");
            this.dockerLog = fakeState.resolve("docker.log");
            Files.createDirectories(bin);
            Files.createDirectories(fakeState);

            exec(root, List.of("git", "init", "--bare", "-b", "main", origin.toString()), Map.of());
            exec(root, List.of("git", "clone", origin.toString(), repo.toString()), Map.of());
            git("config", "user.name", "Test");
            git("config", "user.email", "test@example.com");
            Files.writeString(repo.resolve("README.md"), "v1\n");
            git("add", "README.md");
            git("commit", "-m", "init");
            git("push", "-u", "origin", "main");

            writeExecutable(bin.resolve("flock"), """
                    #!/usr/bin/env bash
                    exit 0
                    """);
            writeExecutable(bin.resolve("docker"), """
                    #!/usr/bin/env bash
                    set -euo pipefail
                    echo "$*" >> "$FAKE_DOCKER_LOG"
                    if [[ "$*" == "compose build" && -f "$FAKE_STATE/fail-build" ]]; then
                        exit 1
                    fi
                    if [[ "$*" == "compose ps -q --status running temporal" ]]; then
                        echo "temporal-cid"
                        exit 0
                    fi
                    if [[ "$*" == "compose ps -q --status running wisp" ]]; then
                        echo "wisp-cid"
                        exit 0
                    fi
                    if [[ "$*" == *"schedule describe"* ]]; then
                        paused="false"
                        if [[ -f "$FAKE_STATE/schedule-paused" ]]; then
                            paused="$(cat "$FAKE_STATE/schedule-paused")"
                        fi
                        printf '{"schedule":{"state":{"paused":%s}}}\\n' "$paused"
                        exit 0
                    fi
                    if [[ "$*" == *"workflow count"* ]]; then
                        if [[ -f "$FAKE_STATE/fail-workflow-count" ]]; then
                            exit 1
                        fi
                        if [[ "$*" == *"WispPhase"* ]]; then
                            line="0:0"
                            if [[ -s "$FAKE_STATE/workflow-plan" ]]; then
                                line="$(head -n 1 "$FAKE_STATE/workflow-plan")"
                                tail -n +2 "$FAKE_STATE/workflow-plan" > "$FAKE_STATE/workflow-plan.next"
                                mv "$FAKE_STATE/workflow-plan.next" "$FAKE_STATE/workflow-plan"
                            fi
                            echo "${line#*:}" > "$FAKE_STATE/pending-total"
                            printf '{"count":"%s"}\\n' "${line%%:*}"
                        else
                            total="0"
                            if [[ -f "$FAKE_STATE/pending-total" ]]; then
                                total="$(cat "$FAKE_STATE/pending-total")"
                            fi
                            printf '{"count":"%s"}\\n' "$total"
                        fi
                        exit 0
                    fi
                    if [[ "$*" == *"pgrep -u agent"* ]]; then
                        if [[ -s "$FAKE_STATE/agent-plan" ]]; then
                            rc="$(head -n 1 "$FAKE_STATE/agent-plan")"
                            tail -n +2 "$FAKE_STATE/agent-plan" > "$FAKE_STATE/agent-plan.next"
                            mv "$FAKE_STATE/agent-plan.next" "$FAKE_STATE/agent-plan"
                            exit "$rc"
                        fi
                        exit 1
                    fi
                    exit 0
                    """);
        }

        String pushNewOriginCommit(String content) throws Exception {
            Path work = origin.getParent().resolve("push-" + System.nanoTime());
            exec(origin.getParent(), List.of("git", "clone", origin.toString(), work.toString()), Map.of());
            exec(work, List.of("git", "config", "user.name", "Test"), Map.of());
            exec(work, List.of("git", "config", "user.email", "test@example.com"), Map.of());
            Files.writeString(work.resolve("README.md"), content + "\n");
            exec(work, List.of("git", "add", "README.md"), Map.of());
            exec(work, List.of("git", "commit", "-m", content), Map.of());
            exec(work, List.of("git", "push", "origin", "main"), Map.of());
            return exec(work, List.of("git", "rev-parse", "HEAD"), Map.of()).output().trim();
        }

        String headSha() throws Exception {
            return git("rev-parse", "HEAD").output().trim();
        }

        Result git(String... args) throws Exception {
            String[] cmd = new String[args.length + 1];
            cmd[0] = "git";
            System.arraycopy(args, 0, cmd, 1, args.length);
            return exec(repo, List.of(cmd), Map.of());
        }

        Result run(Map<String, String> extraEnv) throws Exception {
            var env = new java.util.HashMap<String, String>();
            env.put("PATH", bin + ":" + System.getenv("PATH"));
            env.put("WISP_REPO", repo.toString());
            env.put("WISP_UPDATE_STATE_DIR", stateDir.toString());
            env.put("WISP_UPDATE_POLL_INTERVAL", "0");
            env.put("WISP_UPDATE_DRAIN_TIMEOUT", "10");
            env.put("FAKE_STATE", fakeState.toString());
            env.put("FAKE_DOCKER_LOG", dockerLog.toString());
            env.putAll(extraEnv);
            return exec(repo, List.of("bash", SCRIPT.toString()), env);
        }

        List<String> dockerCalls() throws IOException {
            if (!Files.exists(dockerLog)) {
                return List.of();
            }
            return Files.readAllLines(dockerLog);
        }

        private static Result exec(Path cwd, List<String> cmd, Map<String, String> env) throws Exception {
            ProcessBuilder pb = new ProcessBuilder(cmd).directory(cwd.toFile()).redirectErrorStream(true);
            pb.environment().putAll(env);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes());
            int rc = p.waitFor();
            return new Result(rc, out);
        }

        private static void writeExecutable(Path file, String content) throws IOException {
            Files.writeString(file, content);
            Files.setPosixFilePermissions(file, Set.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE));
        }
    }
}
