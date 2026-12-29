package dev.mikeciav.wisp.ops;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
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
    void retriesAfterFailedBuildIncludingFirstRunWithoutStateFile() throws Exception {
        Fixture f = new Fixture(tmp);
        String initialSha = f.headSha();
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
        String initialSha = f.headSha();
        f.pushNewOriginCommit("v2");
        Files.writeString(f.fakeState.resolve("workflow-plan"), "0:1\n0:1\n");

        Result r = f.run(Map.of("WISP_UPDATE_DRAIN_TIMEOUT", "0"));
        assertThat(r.exitCode()).isNotZero();
        assertThat(r.output()).contains("drain timed out");
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(initialSha);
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

    @Test
    void scheduleDescribeNonNotFoundFailsClosedAndNotFoundSkipsPause() throws Exception {
        Fixture f = new Fixture(tmp);
        String nextSha = f.pushNewOriginCommit("v2");

        Files.writeString(f.fakeState.resolve("describe-error"), "connection refused");
        Result err = f.run(Map.of());
        assertThat(err.exitCode()).isNotZero();
        assertThat(err.output()).contains("could not inspect schedule");
        assertThat(f.dockerCalls()).doesNotContain("compose up -d");

        Files.writeString(f.fakeState.resolve("describe-error"), "rpc error: code = NotFound desc = schedule not found");
        Result notFound = f.run(Map.of());
        assertThat(notFound.exitCode()).isZero();
        assertThat(notFound.output()).contains("skipping pause");
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(nextSha);
        assertThat(f.dockerCalls()).contains("compose up -d");
    }

    @Test
    void unpauseRetriesWhenTemporalIsBrieflyUnavailableAfterUp() throws Exception {
        Fixture f = new Fixture(tmp);
        String nextSha = f.pushNewOriginCommit("v2");
        Files.writeString(f.fakeState.resolve("fail-unpause-times"), "2");

        Result r = f.run(Map.of("WISP_UPDATE_UNPAUSE_ATTEMPTS", "4", "WISP_UPDATE_UNPAUSE_RETRY_DELAY", "0"));
        assertThat(r.exitCode()).isZero();
        assertThat(r.output()).contains("unpaused schedule wisp-poll");
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(nextSha);
        assertThat(f.dockerCalls().stream().filter(c -> c.contains("--unpause")).count()).isEqualTo(3);
    }

    @Test
    void sigtermDuringDrainExitsImmediatelyAndUnpausesSchedule() throws Exception {
        Fixture f = new Fixture(tmp);
        f.pushNewOriginCommit("v2");
        Files.writeString(f.fakeState.resolve("workflow-plan"), "0:1\n0:1\n0:1\n");

        Process p = f.start(Map.of("WISP_UPDATE_POLL_INTERVAL", "30", "WISP_UPDATE_DRAIN_TIMEOUT", "60"));
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()))) {
            String line;
            boolean enteredSleep = false;
            while ((line = reader.readLine()) != null) {
                if (line.contains("waiting 30s")) {
                    enteredSleep = true;
                    break;
                }
            }
            assertThat(enteredSleep).isTrue();
            new ProcessBuilder("kill", "-TERM", String.valueOf(p.pid())).start().waitFor();
            String tail = reader.lines().collect(java.util.stream.Collectors.joining("\n"));
            assertThat(p.waitFor(5, TimeUnit.SECONDS)).isTrue();
            assertThat(p.exitValue()).as("output tail:\n%s", tail).isEqualTo(143);
        }
        assertThat(f.dockerCalls()).doesNotContain("compose up -d");
        assertThat(indexContaining(f.dockerCalls(), "--unpause"))
                .isGreaterThan(indexContaining(f.dockerCalls(), "--pause"));
    }

    @Test
    void rejectsUnsupportedUpdateMode() throws Exception {
        Fixture f = new Fixture(tmp);
        Result r = f.run(Map.of("WISP_UPDATE_MODE", "bogus"));
        assertThat(r.exitCode()).isNotZero();
        assertThat(r.output()).contains("unsupported WISP_UPDATE_MODE");
        assertThat(f.dockerCalls()).isEmpty();
    }

    @Test
    void releaseModeNoOpWhenNoStableReleaseTagsExist() throws Exception {
        Fixture f = new Fixture(tmp);
        f.pushTagOnOriginCommit("v0.1.0-rc.1", f.pushNewOriginCommit("rc"), false);
        f.pushTagOnOriginCommit("latest", f.pushNewOriginCommit("latest"), false);

        Result r = f.run(Map.of("WISP_UPDATE_MODE", "release"));
        assertThat(r.exitCode()).isZero();
        assertThat(r.output()).contains("no stable release tags");
        assertThat(f.dockerCalls()).isEmpty();
    }

    @Test
    void releaseModeSelectsHighestSemverTagIgnoringPrereleasesAndUpgradesFromMain() throws Exception {
        Fixture f = new Fixture(tmp);
        String v020 = f.pushNewOriginCommit("v0.2.0");
        f.pushTagOnOriginCommit("v0.2.0", v020, false);
        String v0100 = f.pushNewOriginCommit("v0.10.0");
        f.pushTagOnOriginCommit("v0.10.0", v0100, true);
        String rc = f.pushNewOriginCommit("v0.10.1-rc.1");
        f.pushTagOnOriginCommit("v0.10.1-rc.1", rc, false);
        f.pushTagOnOriginCommit("v01.0.0", rc, false);
        f.pushTagOnOriginCommit("vnext", rc, false);

        Result r = f.run(Map.of("WISP_UPDATE_MODE", "release"));
        assertThat(r.exitCode()).isZero();
        assertThat(r.output()).contains("v0.10.0");
        assertThat(f.headSha()).isEqualTo(v0100);
        assertThat(f.git("rev-parse", "--abbrev-ref", "HEAD").output().trim()).isEqualTo("HEAD");
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(v0100);
        assertThat(f.dockerCalls()).contains("compose up -d");
    }

    @Test
    void releaseModeUpgradesFromDetachedTagRetriesAfterFailureAndSkipsWhenUpToDate() throws Exception {
        Fixture f = new Fixture(tmp);
        String v1 = f.pushNewOriginCommit("rel1");
        f.pushTagOnOriginCommit("v0.1.0", v1, true);
        Result first = f.run(Map.of("WISP_UPDATE_MODE", "release"));
        assertThat(first.exitCode()).isZero();
        assertThat(f.headSha()).isEqualTo(v1);

        String v2 = f.pushNewOriginCommit("rel2");
        f.pushTagOnOriginCommit("v0.2.0", v2, false);
        Files.writeString(f.fakeState.resolve("fail-build"), "1");
        Result failed = f.run(Map.of("WISP_UPDATE_MODE", "release"));
        assertThat(failed.exitCode()).isNotZero();
        assertThat(f.headSha()).isEqualTo(v2);
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(v1);

        Files.delete(f.fakeState.resolve("fail-build"));
        Result retried = f.run(Map.of("WISP_UPDATE_MODE", "release"));
        assertThat(retried.exitCode()).isZero();
        assertThat(retried.output()).contains("retrying previous incomplete deploy of v0.2.0");
        assertThat(Files.readString(f.stateDir.resolve("deployed-sha")).trim()).isEqualTo(v2);

        int callsBefore = f.dockerCalls().size();
        Result steady = f.run(Map.of("WISP_UPDATE_MODE", "release"));
        assertThat(steady.exitCode()).isZero();
        assertThat(f.dockerCalls()).hasSize(callsBefore);
    }

    @Test
    void releaseModeSkipsFeatureBranchAndDirtyWorkingTree() throws Exception {
        Fixture f = new Fixture(tmp);
        String v1 = f.pushNewOriginCommit("rel1");
        f.pushTagOnOriginCommit("v0.1.0", v1, false);

        f.git("checkout", "-b", "feature/wip");
        Result onBranch = f.run(Map.of("WISP_UPDATE_MODE", "release"));
        assertThat(onBranch.exitCode()).isZero();
        assertThat(onBranch.output()).contains("skipping update");
        assertThat(f.dockerCalls()).isEmpty();

        f.git("checkout", "--detach", "main");
        Files.writeString(f.repo.resolve("README.md"), "dirty\n");
        Result dirty = f.run(Map.of("WISP_UPDATE_MODE", "release"));
        assertThat(dirty.exitCode()).isZero();
        assertThat(dirty.output()).contains("uncommitted changes");
        assertThat(f.dockerCalls()).isEmpty();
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
                    if [[ "$*" == "compose exec -T temporal temporal "* ]]; then
                        # Mirror Temporal CLI v1.10.2: --address belongs on subcommands, not root.
                        if [[ "$*" == "compose exec -T temporal temporal --address "* ]]; then
                            echo "Error: unknown flag: --address" >&2
                            exit 1
                        fi
                        if [[ "$*" != *" --address 127.0.0.1:7233" ]]; then
                            echo "Error: missing --address 127.0.0.1:7233" >&2
                            exit 1
                        fi
                    fi
                    if [[ "$*" == *"schedule describe"* ]]; then
                        if [[ -f "$FAKE_STATE/describe-error" ]]; then
                            cat "$FAKE_STATE/describe-error" >&2
                            exit 1
                        fi
                        if [[ -f "$FAKE_STATE/schedule-paused" && "$(cat "$FAKE_STATE/schedule-paused")" == "true" ]]; then
                            printf '{"schedule":{"state":{"paused":true}}}\\n'
                        else
                            printf '{"schedule":{"state":{}}}\\n'
                        fi
                        exit 0
                    fi
                    if [[ "$*" == *"schedule toggle"* && "$*" == *"--unpause"* ]]; then
                        if [[ -f "$FAKE_STATE/fail-unpause-times" ]]; then
                            rem="$(cat "$FAKE_STATE/fail-unpause-times")"
                            if (( rem > 0 )); then
                                echo $(( rem - 1 )) > "$FAKE_STATE/fail-unpause-times"
                                echo "connection refused" >&2
                                exit 1
                            fi
                        fi
                        exit 0
                    fi
                    if [[ "$*" == *"workflow count"* ]]; then
                        if [[ -f "$FAKE_STATE/fail-workflow-count" ]]; then
                            exit 1
                        fi
                        emit_count() {
                            if [[ "$1" == "0" ]]; then
                                printf '{}\\n'
                            else
                                printf '{"count":"%s"}\\n' "$1"
                            fi
                        }
                        if [[ "$*" == *"WispPhase"* ]]; then
                            line="0:0"
                            if [[ -s "$FAKE_STATE/workflow-plan" ]]; then
                                line="$(head -n 1 "$FAKE_STATE/workflow-plan")"
                                tail -n +2 "$FAKE_STATE/workflow-plan" > "$FAKE_STATE/workflow-plan.next"
                                mv "$FAKE_STATE/workflow-plan.next" "$FAKE_STATE/workflow-plan"
                            fi
                            echo "${line#*:}" > "$FAKE_STATE/pending-total"
                            emit_count "${line%%:*}"
                        else
                            total="0"
                            if [[ -f "$FAKE_STATE/pending-total" ]]; then
                                total="$(cat "$FAKE_STATE/pending-total")"
                            fi
                            emit_count "$total"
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

        void pushTagOnOriginCommit(String tag, String sha, boolean annotated) throws Exception {
            Path work = origin.getParent().resolve("tag-" + System.nanoTime());
            exec(origin.getParent(), List.of("git", "clone", origin.toString(), work.toString()), Map.of());
            exec(work, List.of("git", "config", "user.name", "Test"), Map.of());
            exec(work, List.of("git", "config", "user.email", "test@example.com"), Map.of());
            if (annotated) {
                exec(work, List.of("git", "tag", "-a", tag, "-m", "Release " + tag, sha), Map.of());
            } else {
                exec(work, List.of("git", "tag", tag, sha), Map.of());
            }
            exec(work, List.of("git", "push", "origin", "refs/tags/" + tag), Map.of());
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
            Process p = start(extraEnv);
            String out = new String(p.getInputStream().readAllBytes());
            int rc = p.waitFor();
            return new Result(rc, out);
        }

        Process start(Map<String, String> extraEnv) throws Exception {
            var env = new java.util.HashMap<String, String>();
            env.put("PATH", bin + ":" + System.getenv("PATH"));
            env.put("WISP_REPO", repo.toString());
            env.put("WISP_UPDATE_STATE_DIR", stateDir.toString());
            env.put("WISP_UPDATE_POLL_INTERVAL", "0");
            env.put("WISP_UPDATE_DRAIN_TIMEOUT", "10");
            env.put("WISP_UPDATE_UNPAUSE_RETRY_DELAY", "0");
            env.put("FAKE_STATE", fakeState.toString());
            env.put("FAKE_DOCKER_LOG", dockerLog.toString());
            env.putAll(extraEnv);
            ProcessBuilder pb = new ProcessBuilder("bash", SCRIPT.toString())
                    .directory(repo.toFile())
                    .redirectErrorStream(true);
            pb.environment().putAll(env);
            return pb.start();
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
