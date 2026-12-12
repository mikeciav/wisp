package dev.mikeciav.wisp.git;

import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.Workspace;
import dev.mikeciav.wisp.safety.SecretLeak;
import dev.mikeciav.wisp.safety.SecretScanner;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

@Component
public class GitActivitiesImpl implements GitActivities {

    public static final String DEFAULT_REMOTE_FORMAT = "https://github.com/%s/%s.git";

    private static final String HEADS = "refs/heads/";
    private static final String AGENT_GROUP = "agent";

    private final WispProperties props;
    private final AccountRegistry accounts;
    private final String remoteFormat;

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
        Map<String, String> auth = GitCli.authEnv(accounts.githubToken(account));
        Path mirror = mirrorPath(issue.owner(), issue.repo());
        Path worktree = props.paths().work().resolve(issue.owner()).resolve(issue.repo()).resolve(String.valueOf(issue.number()));
        String branch = branchName(issue.number());

        if (Files.isDirectory(mirror)) {
            // A fetch refuses to update a branch that is checked out, so clear the worktree first.
            removeWorktree(mirror, worktree);
            GitCli.run(mirror, auth, "remote", "update", "--prune");
        } else {
            createDirectories(mirror.getParent());
            GitCli.run(mirror.getParent(), auth, "clone", "--mirror",
                    remoteFormat.formatted(issue.owner(), issue.repo()), mirror.toString());
            deleteTree(worktree);
        }

        String defaultRef = GitCli.run(mirror, Map.of(), "symbolic-ref", "HEAD").out().strip();
        String base = defaultRef.startsWith(HEADS) ? defaultRef.substring(HEADS.length()) : defaultRef;

        createDirectories(worktree.getParent());
        boolean exists = GitCli.exec(mirror, Map.of(), "show-ref", "--verify", "--quiet", HEADS + branch).exit() == 0;
        if (exists) {
            GitCli.run(mirror, Map.of(), "worktree", "add", worktree.toString(), branch);
        } else {
            GitCli.run(mirror, Map.of(), "worktree", "add", "-b", branch, worktree.toString(), base);
        }
        shareWithAgent(worktree);
        return new Workspace(worktree.toString(), branch, base, exists);
    }

    @Override
    public boolean commitAll(String workspacePath, String message) {
        Path dir = Path.of(workspacePath);
        GitCli.run(dir, Map.of(), "add", "-A");
        if (GitCli.exec(dir, Map.of(), "diff", "--cached", "--quiet").exit() == 0) {
            return false;
        }
        GitCli.run(dir, Map.of(), "-c", "user.name=Wisp", "-c", "user.email=wisp@localhost", "commit", "-m", message);
        return true;
    }

    @Override
    public boolean hasCommitsAhead(Workspace ws) {
        String count = GitCli.run(Path.of(ws.path()), Map.of(), "rev-list", "--count", ws.baseBranch() + "..HEAD").out().strip();
        return Integer.parseInt(count) > 0;
    }

    @Override
    public void push(Workspace ws, String account) {
        Path dir = Path.of(ws.path());
        String range = ws.baseBranch();
        String diff = GitCli.run(dir, Map.of(), "diff", range + "...HEAD").out();
        String messages = GitCli.run(dir, Map.of(), "log", range + "..HEAD", "--format=%B").out();
        SecretScanner scanner = new SecretScanner(accounts.namedSecretValues());
        List<String> leaked = new ArrayList<>(scanner.leakedNames(diff));
        scanner.leakedNames(messages).stream().filter(n -> !leaked.contains(n)).forEach(leaked::add);
        if (!leaked.isEmpty()) {
            throw SecretLeak.of(leaked);
        }
        // The mirror clone sets remote.origin.mirror=true, which would make a plain push
        // behave like --mirror. Disable it and push exactly one branch, never forced.
        String ref = HEADS + ws.branch();
        GitCli.run(dir, GitCli.authEnv(accounts.githubToken(account)),
                "-c", "remote.origin.mirror=false", "push", "origin", ref + ":" + ref);
    }

    @Override
    public void removeWorkspace(Workspace ws) {
        Path worktree = Path.of(ws.path());
        Path repoDir = worktree.getParent();
        Path mirror = mirrorPath(repoDir.getParent().getFileName().toString(), repoDir.getFileName().toString());
        if (Files.isDirectory(mirror)) {
            removeWorktree(mirror, worktree);
        } else {
            deleteTree(worktree);
        }
    }

    private void removeWorktree(Path mirror, Path worktree) {
        if (Files.exists(worktree)) {
            GitCli.exec(mirror, Map.of(), "worktree", "remove", "--force", worktree.toString());
            deleteTree(worktree);
        }
        GitCli.run(mirror, Map.of(), "worktree", "prune");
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

    private Path mirrorPath(String owner, String repo) {
        return props.paths().repos().resolve(owner).resolve(repo + ".git");
    }

    private static String branchName(int number) {
        return "wisp/issue-" + number;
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
