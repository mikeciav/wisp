package dev.mikeciav.wisp.git;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.mikeciav.wisp.config.AccountProperties;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.Workspace;
import io.temporal.failure.ApplicationFailure;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitActivitiesImplTest {

    private static final String TOKEN = "ghp_testtoken1234";
    private static final IssueRef ISSUE = new IssueRef("acme", "app", 7);
    private static final String[] IDENTITY = {"-c", "user.name=Seed", "-c", "user.email=seed@localhost"};

    @TempDir
    Path tmp;

    Path remote;
    Path scratch;
    GitActivitiesImpl git;

    @BeforeEach
    void setUp() throws IOException {
        remote = tmp.resolve("remote/acme/app.git");
        Files.createDirectories(remote);
        GitCli.run(remote, Map.of(), "init", "--bare", "--object-format=sha256", "-b", "main");
        scratch = tmp.resolve("scratch");
        Files.createDirectories(scratch);
        GitCli.run(scratch, Map.of(), "init", "--object-format=sha256", "-b", "main");
        GitCli.run(scratch, Map.of(), "remote", "add", "origin", remote.toString());
        Files.writeString(scratch.resolve("seed.txt"), "seed\n");
        commitScratch("seed");
        GitCli.run(scratch, Map.of(), "push", "origin", "main");

        Files.writeString(tmp.resolve("gh"), TOKEN + "\n");
        Files.writeString(tmp.resolve("claude"), "sk-claude-token-5678\n");
        AccountProperties account = new AccountProperties(tmp.resolve("gh"), tmp.resolve("claude"), "topic", List.of("acme/app"), null);
        WispProperties props = new WispProperties(null, Map.of("mike", account),
                new WispProperties.Agent(2, null, null, 0.9, true, "none", "claude"), null, null,
                new WispProperties.Paths(tmp.resolve("repos"), tmp.resolve("work"), tmp.resolve("homes")));
        git = new GitActivitiesImpl(props, new AccountRegistry(props), "file://" + tmp.resolve("remote") + "/%s/%s.git");
    }

    private void commitScratch(String message) {
        GitCli.run(scratch, Map.of(), "add", "-A");
        GitCli.run(scratch, Map.of(), concat(IDENTITY, "commit", "-m", message));
    }

    private static String[] concat(String[] a, String... b) {
        String[] out = new String[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private String remoteRefs() {
        return GitCli.run(remote, Map.of(), "for-each-ref", "--format=%(refname) %(objectname)").out();
    }

    @Test
    void newBranchFromDefault() {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");

        assertThat(ws.continuedExistingBranch()).isFalse();
        assertThat(ws.branch()).isEqualTo("wisp/issue-7");
        assertThat(ws.baseBranch()).isEqualTo("main");
        assertThat(Path.of(ws.path()).resolve("seed.txt")).hasContent("seed\n");
    }

    @Test
    void continuesExistingRemoteBranch() throws IOException {
        GitCli.run(scratch, Map.of(), "checkout", "-b", "wisp/issue-7");
        Files.writeString(scratch.resolve("extra.txt"), "extra\n");
        commitScratch("extra");
        GitCli.run(scratch, Map.of(), "push", "origin", "wisp/issue-7");

        Workspace ws = git.prepareWorkspace(ISSUE, "mike");

        assertThat(ws.continuedExistingBranch()).isTrue();
        assertThat(Path.of(ws.path()).resolve("extra.txt")).exists();
    }

    @Test
    void prepareTwiceGivesCleanWorktree() throws IOException {
        Workspace first = git.prepareWorkspace(ISSUE, "mike");
        Path stray = Path.of(first.path()).resolve("stray.txt");
        Files.writeString(stray, "junk");

        Workspace second = git.prepareWorkspace(ISSUE, "mike");

        assertThat(second.path()).isEqualTo(first.path());
        assertThat(stray).doesNotExist();
        assertThat(Path.of(second.path()).resolve("seed.txt")).exists();
    }

    @Test
    void commitAllReturnsFalseWhenNothingChanged() {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");

        assertThat(git.commitAll(ws.path(), "nothing")).isFalse();
        assertThat(git.hasCommitsAhead(ws)).isFalse();
    }

    @Test
    void commitAllCommitsChanges() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Files.writeString(Path.of(ws.path()).resolve("new.txt"), "new\n");

        assertThat(git.commitAll(ws.path(), "add new")).isTrue();

        assertThat(git.hasCommitsAhead(ws)).isTrue();
        assertThat(GitCli.run(Path.of(ws.path()), Map.of(), "log", "-1", "--format=%an <%ae>").out().strip())
                .isEqualTo("Wisp <wisp@localhost>");
    }

    @Test
    void pushSendsBranchToRemote() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Files.writeString(Path.of(ws.path()).resolve("new.txt"), "new\n");
        git.commitAll(ws.path(), "add new");

        git.push(ws, "mike");

        assertThat(remoteRefs()).contains("refs/heads/wisp/issue-7");
    }

    @Test
    void pushLeavesOtherRemoteBranchesAlone() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        // Created after the mirror was updated, so the mirror has never seen it.
        GitCli.run(scratch, Map.of(), "push", "origin", "main:refs/heads/other");
        String mainBefore = GitCli.run(remote, Map.of(), "rev-parse", "refs/heads/main").out();
        Files.writeString(Path.of(ws.path()).resolve("new.txt"), "new\n");
        git.commitAll(ws.path(), "add new");

        git.push(ws, "mike");

        assertThat(remoteRefs()).contains("refs/heads/other", "refs/heads/wisp/issue-7");
        assertThat(GitCli.run(remote, Map.of(), "rev-parse", "refs/heads/main").out()).isEqualTo(mainBefore);
    }

    @Test
    void pushBlocksDiffContainingToken() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Files.writeString(Path.of(ws.path()).resolve("oops.txt"), "key=" + TOKEN + "\n");
        git.commitAll(ws.path(), "innocent");

        assertThatThrownBy(() -> git.push(ws, "mike"))
                .isInstanceOfSatisfying(ApplicationFailure.class, f -> {
                    assertThat(f.getType()).isEqualTo("SecretLeak");
                    assertThat(f.getMessage()).doesNotContain(TOKEN);
                });
        assertThat(remoteRefs()).doesNotContain("wisp/issue-7");
    }

    @Test
    void pushBlocksCommitMessageContainingToken() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Files.writeString(Path.of(ws.path()).resolve("new.txt"), "new\n");
        git.commitAll(ws.path(), "uses " + TOKEN);

        assertThatThrownBy(() -> git.push(ws, "mike")).isInstanceOf(ApplicationFailure.class);
        assertThat(remoteRefs()).doesNotContain("wisp/issue-7");
    }

    @Test
    void removeWorkspaceDeletesWorktree() {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");

        git.removeWorkspace(ws);

        assertThat(Path.of(ws.path())).doesNotExist();
    }

    @Test
    void failureMessageHasStderrTailWithoutToken() {
        assertThatThrownBy(() -> GitCli.run(tmp, GitCli.authEnv(TOKEN), "rev-parse", "--verify", "nope"))
                .isInstanceOf(GitException.class)
                .hasMessageNotContaining(TOKEN);
    }

    @Test
    void authEnvNeverInArgs() {
        Map<String, String> env = GitCli.authEnv("tok");
        String basic = Base64.getEncoder().encodeToString("x-access-token:tok".getBytes());

        assertThat(env.get("GIT_CONFIG_VALUE_0")).contains(basic);
        List<String> args = GitCli.command("-c", "remote.origin.mirror=false", "push", "origin",
                "refs/heads/wisp/issue-7:refs/heads/wisp/issue-7");
        assertThat(String.join(" ", args)).doesNotContain(basic).doesNotContain("tok");
    }
}
