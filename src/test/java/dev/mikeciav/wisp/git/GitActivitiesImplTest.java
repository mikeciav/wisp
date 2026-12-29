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
                .isInstanceOfSatisfying(ApplicationFailure.class, f -> assertLeak(f));
        assertThat(remoteRefs()).doesNotContain("wisp/issue-7");
    }

    @SuppressWarnings("unchecked")
    private static void assertLeak(ApplicationFailure f) {
        assertThat(f.getType()).isEqualTo("SecretLeak");
        assertThat(f.isNonRetryable()).isTrue();
        assertThat(f.getMessage()).doesNotContain(TOKEN);
        assertThat((List<String>) f.getDetails().get(List.class)).containsExactly("mike github token");
    }

    @Test
    void pushBlocksTokenHiddenByGitattributes() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Path dir = Path.of(ws.path());
        Files.writeString(dir.resolve(".gitattributes"), "* binary\n");
        Files.writeString(dir.resolve("hidden.txt"), "key=" + TOKEN + "\n");
        git.commitAll(ws.path(), "innocent");

        assertThatThrownBy(() -> git.push(ws, "mike"))
                .isInstanceOfSatisfying(ApplicationFailure.class, f -> assertLeak(f));
        assertThat(remoteRefs()).doesNotContain("wisp/issue-7");
    }

    @Test
    void unpushedWorkOfOtherIssueSurvivesPrepare() throws IOException {
        Workspace a = git.prepareWorkspace(new IssueRef("acme", "app", 7), "mike");
        Files.writeString(Path.of(a.path()).resolve("a.txt"), "a\n");
        git.commitAll(a.path(), "work on a");
        String before = GitCli.run(Path.of(a.path()), Map.of(), "rev-parse", "HEAD").out();

        Workspace b = git.prepareWorkspace(new IssueRef("acme", "app", 8), "mike");

        assertThat(b.continuedExistingBranch()).isFalse();
        assertThat(GitCli.run(Path.of(a.path()), Map.of(), "rev-parse", "HEAD").out()).isEqualTo(before);
        assertThat(git.hasCommitsAhead(a)).isTrue();
        git.push(a, "mike");
        String pushed = GitCli.run(remote, Map.of(), "rev-parse", "refs/heads/wisp/issue-7").out().strip();
        assertThat(pushed).isEqualTo(before.strip());
        assertThat(GitCli.exec(remote, Map.of(), "merge-base", "--is-ancestor", "refs/heads/main", pushed).exit()).isZero();
    }

    @Test
    void agentRewrittenDotGitIsIgnored() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Path decoy = tmp.resolve("decoy");
        Files.createDirectories(decoy);
        GitCli.run(decoy, Map.of(), "init");
        Path hook = decoy.resolve(".git/hooks/pre-commit");
        Path marker = tmp.resolve("hook-ran");
        Files.writeString(hook, "#!/bin/sh\ntouch " + marker + "\n");
        hook.toFile().setExecutable(true);
        Path dir = Path.of(ws.path());
        Files.writeString(dir.resolve(".git"), "gitdir: " + decoy.resolve(".git") + "\n");
        Files.writeString(dir.resolve("new.txt"), "new\n");

        assertThat(git.commitAll(ws.path(), "add new")).isTrue();

        assertThat(marker).doesNotExist();
        assertThat(git.hasCommitsAhead(ws)).isTrue();
        git.push(ws, "mike");
        assertThat(remoteRefs()).contains("refs/heads/wisp/issue-7");
    }

    @Test
    void rejectsWorkspaceOutsideWorkDir() {
        assertThatThrownBy(() -> git.commitAll(tmp.resolve("elsewhere").toString(), "x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void commitAllNeutralizesMentionsAndClosingKeywords() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Files.writeString(Path.of(ws.path()).resolve("a.txt"), "a\n");

        assertThat(git.commitAll(ws.path(), "Fix for @alice\n\nCloses #99")).isTrue();

        String msg = GitCli.run(tmp.resolve("repos/acme/app.git"), Map.of(),
                "log", "-1", "--format=%B", "refs/heads/wisp/issue-7").out();
        assertThat(msg).doesNotContain("@alice").doesNotContain("Closes #99");
        assertThat(msg).contains("@\u200Balice").contains("C\u200Bloses #99");
    }

    @Test
    void commitAllIgnoresSymlinkedDotGitPointingToAnotherWorktree() throws IOException {
        Workspace ws1 = git.prepareWorkspace(ISSUE, "mike");
        Workspace ws2 = git.prepareWorkspace(new IssueRef("acme", "app", 8), "mike");
        Path dotGit1 = Path.of(ws1.path()).resolve(".git");
        Path dotGit2 = Path.of(ws2.path()).resolve(".git");
        Files.delete(dotGit1);
        Files.createSymbolicLink(dotGit1, dotGit2);
        Files.writeString(Path.of(ws1.path()).resolve("from-1.txt"), "one\n");

        assertThat(git.commitAll(ws1.path(), "commit on 7")).isTrue();

        assertThat(git.hasCommitsAhead(ws1)).isTrue();
        assertThat(git.hasCommitsAhead(ws2)).isFalse();
    }

    @Test
    void pushBlocksSecretAddedAndDeletedInIntermediateCommit() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Path secretFile = Path.of(ws.path()).resolve("leak.txt");
        Files.writeString(secretFile, "oops=" + TOKEN + "\n");
        git.commitAll(ws.path(), "add secret");
        Files.delete(secretFile);
        git.commitAll(ws.path(), "remove secret");

        assertThatThrownBy(() -> git.push(ws, "mike"))
                .isInstanceOfSatisfying(ApplicationFailure.class, f -> assertLeak(f));
        assertThat(remoteRefs()).doesNotContain("wisp/issue-7");
    }

    @Test
    void pushBlocksSecretIntroducedInMergeCommit() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Path wt = Path.of(ws.path());
        Files.writeString(wt.resolve("shared.txt"), "branch-version\n");
        git.commitAll(ws.path(), "branch edit");

        // Advance origin/main with a conflicting edit to the same file, then merge into the issue branch.
        Files.writeString(scratch.resolve("shared.txt"), "main-version\n");
        commitScratch("main edit");
        GitCli.run(scratch, Map.of(), "push", "origin", "main");

        Path bare = tmp.resolve("repos/acme/app.git");
        GitCli.run(bare, Map.of(), "fetch", "--prune", "origin");
        GitCli.GitResult merge = GitCli.exec(wt, Map.of(),
                concat(IDENTITY, "merge", "--no-commit", "refs/remotes/origin/main"));
        assertThat(merge.exit()).isNotZero();
        // Resolve the conflict by writing a secret directly in the merge commit.
        Files.writeString(wt.resolve("shared.txt"), "merged=" + TOKEN + "\n");
        GitCli.run(wt, Map.of(), "add", "shared.txt");
        GitCli.run(wt, Map.of(), concat(IDENTITY, "commit", "-m", "merge main"));
        String parents = GitCli.run(wt, Map.of(), "rev-list", "--parents", "-n", "1", "HEAD").out().strip();
        assertThat(parents.split(" ")).hasSize(3);

        assertThatThrownBy(() -> git.push(ws, "mike"))
                .isInstanceOfSatisfying(ApplicationFailure.class, f -> assertLeak(f));
        assertThat(remoteRefs()).doesNotContain("wisp/issue-7");
    }

    @Test
    void pushBlocksCommitMessageContainingToken() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Files.writeString(Path.of(ws.path()).resolve("new.txt"), "new\n");
        git.commitAll(ws.path(), "uses " + TOKEN);

        assertThatThrownBy(() -> git.push(ws, "mike"))
                .isInstanceOfSatisfying(ApplicationFailure.class, f -> assertLeak(f));
        assertThat(remoteRefs()).doesNotContain("wisp/issue-7");
    }

    @Test
    void deleteBranchRemovesWorktreeLocalBranchAndRemoteBranch() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Files.writeString(Path.of(ws.path()).resolve("a.txt"), "a\n");
        git.commitAll(ws.path(), "add a");
        git.push(ws, "mike");
        assertThat(remoteRefs()).contains("refs/heads/wisp/issue-7");

        git.deleteBranch(ISSUE, ws.branch(), "mike");

        assertThat(Path.of(ws.path())).doesNotExist();
        assertThat(remoteRefs()).doesNotContain("refs/heads/wisp/issue-7");
        String localRefs = GitCli.run(tmp.resolve("repos/acme/app.git"), Map.of(),
                "for-each-ref", "--format=%(refname)").out();
        assertThat(localRefs).doesNotContain("wisp/issue-7");
        // Idempotent when remote branch was already deleted (e.g. GitHub auto-delete on merge).
        git.deleteBranch(ISSUE, ws.branch(), "mike");
    }

    @Test
    void deleteBranchDeletesRemoteBranchEvenWhenLocalBareRepoIsAbsent() throws IOException {
        Workspace ws = git.prepareWorkspace(ISSUE, "mike");
        Files.writeString(Path.of(ws.path()).resolve("a.txt"), "a\n");
        git.commitAll(ws.path(), "add a");
        git.push(ws, "mike");
        assertThat(remoteRefs()).contains("refs/heads/wisp/issue-7");

        // Simulate missing local bare repo (e.g. fresh container or cleaned cache).
        Path bare = tmp.resolve("repos/acme/app.git");
        try (var walk = Files.walk(bare)) {
            for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
        assertThat(bare).doesNotExist();

        git.deleteBranch(ISSUE, ws.branch(), "mike");

        assertThat(Path.of(ws.path())).doesNotExist();
        assertThat(remoteRefs()).doesNotContain("refs/heads/wisp/issue-7");
    }

    @Test
    void deleteBranchRefusesMismatchedOrUnsafeBranchNames() {
        for (String bad : List.of("main", "wisp/issue-8", "wisp/issue-*", "wisp/issue-7/../main",
                "wisp/issue-7:refs/heads/main")) {
            assertThatThrownBy(() -> git.deleteBranch(ISSUE, bad, "mike"))
                    .as(bad)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Refusing to delete");
        }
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
                .hasMessageNotContaining(TOKEN)
                .hasMessageStartingWith("git rev-parse failed");
        assertThatThrownBy(() -> GitCli.run(tmp, Map.of(), "-c", "core.x=y", "rev-parse", "--verify", "nope"))
                .hasMessageStartingWith("git rev-parse failed");
    }

    @Test
    void authEnvNeverInArgs() {
        Map<String, String> env = GitCli.authEnv("tok");
        String basic = Base64.getEncoder().encodeToString("x-access-token:tok".getBytes());

        assertThat(env.get("GIT_CONFIG_VALUE_0")).contains(basic);
        String[] pushArgs = GitActivitiesImpl.pushArgs("https://github.com/acme/app.git", "wisp/issue-7");
        assertThat(GitCli.command(pushArgs)).containsExactly("git", "push", "https://github.com/acme/app.git",
                "refs/heads/wisp/issue-7:refs/heads/wisp/issue-7");
        assertThat(String.join(" ", GitCli.command(pushArgs))).doesNotContain(basic).doesNotContain("tok");
    }
}
