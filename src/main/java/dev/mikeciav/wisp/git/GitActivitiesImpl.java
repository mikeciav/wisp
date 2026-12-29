package dev.mikeciav.wisp.git;

import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.github.GitHubActivitiesImpl;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.Workspace;
import dev.mikeciav.wisp.safety.SecretLeak;
import dev.mikeciav.wisp.safety.SecretScanner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Keeps one bare clone per repo. Remote branches live only under refs/remotes/origin/*, so a fetch
 * never touches the local refs/heads/wisp/issue-* branches of other in-flight issues.
 */
@Component
public class GitActivitiesImpl implements GitActivities {

    public static final String DEFAULT_REMOTE_FORMAT = "https://github.com/%s/%s.git";

    private static final String HEADS = "refs/heads/";
    private static final String REMOTE_HEADS = "refs/remotes/origin/";
    private static final String AGENT_GROUP = "agent";

    private final WispProperties props;
    private final AccountRegistry accounts;
    private final String remoteFormat;
    private final Map<String, ReentrantLock> repoLocks = new ConcurrentHashMap<>();

    @Autowired
    public GitActivitiesImpl(WispProperties props, AccountRegistry accounts) {
        this(props, accounts, DEFAULT_REMOTE_FORMAT);
    }

    GitActivitiesImpl(WispProperties props, AccountRegistry accounts, String remoteFormat) {
        this.props = props;
        this.accounts = accounts;
        this.remoteFormat = remoteFormat;
    }

    @Override
    public Workspace prepareWorkspace(IssueRef issue, String account) {
        return withLock(issue.owner(), issue.repo(), () -> {
            Map<String, String> auth = GitCli.authEnv(accounts.githubToken(account));
            Path bare = barePath(issue.owner(), issue.repo());
            Path worktree = worktreePath(issue.owner(), issue.repo(), issue.number());
            String branch = branchName(issue.number());

            if (Files.isDirectory(bare)) {
                removeWorktree(bare, worktree);
            } else {
                createDirectories(bare.getParent());
                cloneBareAtomically(bare, auth, remoteFormat.formatted(issue.owner(), issue.repo()));
                deleteTree(worktree);
            }
            GitCli.run(bare, auth, "fetch", "--prune", "origin");
            GitCli.run(bare, auth, "remote", "set-head", "origin", "--auto");

            String head = GitCli.run(bare, Map.of(), "symbolic-ref", REMOTE_HEADS + "HEAD").out().strip();
            String base = head.substring(REMOTE_HEADS.length());

            createDirectories(worktree.getParent());
            boolean exists = GitCli.exec(bare, Map.of(), "show-ref", "--verify", "--quiet", REMOTE_HEADS + branch).exit() == 0;
            String start = exists ? REMOTE_HEADS + branch : REMOTE_HEADS + base;
            // -B resets the local branch to the remote state: a retry discards unpushed local commits.
            GitCli.run(bare, Map.of(), "worktree", "add", "--no-track", "-B", branch, worktree.toString(), start);
            shareWithAgent(worktree);
            return new Workspace(worktree.toString(), branch, base, exists);
        });
    }

    @Override
    public boolean commitAll(String workspacePath, String message) {
        Located loc = locate(workspacePath);
        return withLock(loc.owner(), loc.repo(), () -> {
            Path bare = barePath(loc.owner(), loc.repo());
            // Pin the git dir: never let git discover the repo from the agent-writable worktree.
            Map<String, String> env = Map.of("GIT_DIR", adminDir(bare, loc.worktree()).toString(),
                    "GIT_WORK_TREE", loc.worktree().toString());
            String[] safe = {"-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false", "-c", "commit.gpgsign=false"};
            GitCli.run(loc.worktree(), env, concat(safe, "add", "-A"));
            if (GitCli.exec(loc.worktree(), env, concat(safe, "diff", "--cached", "--quiet")).exit() == 0) {
                return false;
            }
            GitCli.run(loc.worktree(), env, concat(safe, "-c", "user.name=Wisp", "-c", "user.email=wisp@localhost",
                    "commit", "-m", GitHubActivitiesImpl.neutralizeText(message)));
            return true;
        });
    }

    @Override
    public boolean hasCommitsAhead(Workspace ws) {
        Located loc = locate(ws.path());
        return withLock(loc.owner(), loc.repo(), () -> {
            String count = GitCli.run(barePath(loc.owner(), loc.repo()), Map.of(), "rev-list", "--count",
                    REMOTE_HEADS + ws.baseBranch() + ".." + HEADS + ws.branch()).out().strip();
            return Integer.parseInt(count) > 0;
        });
    }

    @Override
    public void push(Workspace ws, String account) {
        Located loc = locate(ws.path());
        withLock(loc.owner(), loc.repo(), () -> {
            Path bare = barePath(loc.owner(), loc.repo());
            String base = REMOTE_HEADS + ws.baseBranch();
            String ref = HEADS + ws.branch();
            // Scan every commit patch (including merge commits via --cc) and message being pushed, from the bare
            // repo, with attributes and diff drivers disabled so nothing is hidden as binary or in intermediate commits.
            String patches = GitCli.run(bare, Map.of(), "log", "-p", "--cc", "--text", "--no-textconv", "--no-ext-diff",
                    base + ".." + ref).out();
            List<String> leaked = new SecretScanner(accounts.namedSecretValues()).leakedNames(patches);
            if (!leaked.isEmpty()) {
                throw SecretLeak.of(leaked);
            }
            String url = remoteFormat.formatted(loc.owner(), loc.repo());
            GitCli.run(bare, GitCli.authEnv(accounts.githubToken(account)), pushArgs(url, ws.branch()));
            return null;
        });
    }

    /** Plain single-branch push to a URL built here; never forced, never a configured remote. */
    static String[] pushArgs(String url, String branch) {
        String ref = HEADS + branch;
        return new String[] {"push", url, ref + ":" + ref};
    }

    @Override
    public void removeWorkspace(Workspace ws) {
        Located loc = locate(ws.path());
        withLock(loc.owner(), loc.repo(), () -> {
            Path bare = barePath(loc.owner(), loc.repo());
            if (Files.isDirectory(bare)) {
                removeWorktree(bare, loc.worktree());
            } else {
                deleteTree(loc.worktree());
            }
            return null;
        });
    }

    @Override
    public void deleteBranch(IssueRef issue, String branch, String account) {
        if (!branchName(issue.number()).equals(branch)) {
            throw new IllegalArgumentException(
                    "Refusing to delete branch '" + branch + "' for issue #" + issue.number());
        }
        withLock(issue.owner(), issue.repo(), () -> {
            Path bare = barePath(issue.owner(), issue.repo());
            Path worktree = worktreePath(issue.owner(), issue.repo(), issue.number());
            boolean hasBare = Files.isDirectory(bare);
            if (hasBare) {
                removeWorktree(bare, worktree);
                GitCli.exec(bare, Map.of(), "update-ref", "-d", HEADS + branch);
                GitCli.exec(bare, Map.of(), "update-ref", "-d", REMOTE_HEADS + branch);
            } else {
                deleteTree(worktree);
            }
            String url = remoteFormat.formatted(issue.owner(), issue.repo());
            Map<String, String> auth = GitCli.authEnv(accounts.githubToken(account));
            deleteRemoteBranch(hasBare ? bare : null, url, branch, auth);
            return null;
        });
    }

    private static void deleteRemoteBranch(Path existingBare, String url, String branch, Map<String, String> auth) {
        String remoteRef = GitCli.run(existingBare, auth, "ls-remote", "--heads", url, HEADS + branch).out().strip();
        if (remoteRef.isEmpty()) {
            return;
        }
        if (existingBare != null) {
            pushDelete(existingBare, url, branch, auth);
            return;
        }
        // Without a local bare repo on disk, push --delete from a disposable empty bare repo matching the remote hash.
        String objectFormat = remoteRef.split("\\s+", 2)[0].length() == 64 ? "sha256" : "sha1";
        Path tmp = null;
        try {
            tmp = Files.createTempDirectory("wisp-delete-branch-");
            GitCli.run(tmp, Map.of(), "init", "--bare", "--quiet", "--object-format=" + objectFormat);
            pushDelete(tmp, url, branch, auth);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            if (tmp != null) {
                deleteTree(tmp);
            }
        }
    }

    private static void pushDelete(Path repoDir, String url, String branch, Map<String, String> auth) {
        GitCli.GitResult del = GitCli.exec(repoDir, auth, deleteRemoteArgs(url, branch));
        if (del.exit() != 0 && !del.err().contains("remote ref does not exist")) {
            throw new GitException("git push failed (exit " + del.exit() + "): " + del.err().strip());
        }
    }

    /** Plain remote branch delete to a URL built here; never forced. */
    static String[] deleteRemoteArgs(String url, String branch) {
        return new String[] {"push", url, "--delete", HEADS + branch};
    }

    private void removeWorktree(Path bare, Path worktree) {
        if (Files.exists(worktree)) {
            GitCli.exec(bare, Map.of(), "worktree", "remove", "--force", worktree.toString());
            deleteTree(worktree);
        }
        GitCli.run(bare, Map.of(), "worktree", "prune");
    }

    /**
     * Clones into a sibling temp directory, configures the remote-tracking refspec and removes local heads, then
     * moves the completed bare repo into place so an interrupted clone never leaves a broken repo behind.
     */
    private static void cloneBareAtomically(Path bare, Map<String, String> auth, String remoteUrl) {
        Path tmp = bare.getParent().resolve(bare.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            GitCli.run(bare.getParent(), auth, "clone", "--bare", remoteUrl, tmp.toString());
            GitCli.run(tmp, Map.of(), "config", "remote.origin.fetch", "+refs/heads/*:" + REMOTE_HEADS + "*");
            // The clone copied remote branches into refs/heads; only wisp branches may live there.
            String heads = GitCli.run(tmp, Map.of(), "for-each-ref", "--format=%(refname)", HEADS).out();
            for (String ref : heads.split("\n")) {
                if (!ref.isBlank()) {
                    GitCli.run(tmp, Map.of(), "update-ref", "-d", ref.strip());
                }
            }
            Files.move(tmp, bare);
        } catch (IOException e) {
            deleteTree(tmp);
            throw new UncheckedIOException(e);
        } catch (RuntimeException e) {
            deleteTree(tmp);
            throw e;
        }
    }

    /** Finds the worktree's admin dir from git's own records in the bare repo, not the worktree's .git file. */
    private static Path adminDir(Path bare, Path worktree) {
        // Resolve symlinks only on the worktree directory itself, never on agent-writable .git inside it.
        Path wanted = real(worktree).resolve(".git");
        Path admins = bare.resolve("worktrees");
        try (Stream<Path> dirs = Files.isDirectory(admins) ? Files.list(admins) : Stream.empty()) {
            for (Path dir : dirs.toList()) {
                Path gitdir = dir.resolve("gitdir");
                if (Files.isRegularFile(gitdir)) {
                    Path recorded = Path.of(Files.readString(gitdir).strip());
                    Path parent = recorded.getParent();
                    Path normalized = parent == null ? recorded : real(parent).resolve(recorded.getFileName());
                    if (normalized.equals(wanted)) {
                        return dir;
                    }
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        throw new GitException("No registered worktree for " + worktree);
    }

    private static Path real(Path p) {
        try {
            return p.toRealPath();
        } catch (IOException e) {
            return p.toAbsolutePath().normalize();
        }
    }

    private record Located(String owner, String repo, Path worktree) {}

    /** Maps a workspace path to its repo by the layout paths.work/owner/repo/n. */
    private Located locate(String workspacePath) {
        Path work = props.paths().work().toAbsolutePath().normalize();
        Path path = Path.of(workspacePath).toAbsolutePath().normalize();
        if (!path.startsWith(work) || work.relativize(path).getNameCount() != 3) {
            throw new IllegalArgumentException("Workspace is not under the work directory: " + workspacePath);
        }
        Path rel = work.relativize(path);
        return new Located(rel.getName(0).toString(), rel.getName(1).toString(), path);
    }

    private <T> T withLock(String owner, String repo, Supplier<T> action) {
        ReentrantLock lock = repoLocks.computeIfAbsent((owner + "/" + repo).toLowerCase(Locale.ROOT), k -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private void shareWithAgent(Path worktree) {
        if (!"setpriv".equals(props.agent().sandbox())) {
            return;
        }
        runTool("chgrp", "-R", AGENT_GROUP, worktree.toString());
        runTool("chmod", "-R", "g+rwX", worktree.toString());
    }

    private static void runTool(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String output = new String(p.getInputStream().readAllBytes());
            if (p.waitFor() != 0) {
                throw new GitException(cmd[0] + " failed: " + output.strip());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GitException(cmd[0] + " interrupted", e);
        }
    }

    private Path barePath(String owner, String repo) {
        return props.paths().repos().resolve(owner).resolve(repo + ".git");
    }

    private Path worktreePath(String owner, String repo, int number) {
        return props.paths().work().resolve(owner).resolve(repo).resolve(String.valueOf(number));
    }

    private static String branchName(int number) {
        return "wisp/issue-" + number;
    }

    private static String[] concat(String[] a, String... b) {
        String[] out = new String[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static void createDirectories(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
