package dev.mikeciav.wisp.git;

import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.model.Workspace;
import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface GitActivities {

    Workspace prepareWorkspace(IssueRef issue, String account);

    /** Stages everything and commits. Returns false when there was nothing to commit. */
    boolean commitAll(String workspacePath, String message);

    boolean hasCommitsAhead(Workspace ws);

    /** Scans the branch for known secrets, then pushes it. Throws a SecretLeak failure on a hit. */
    void push(Workspace ws, String account);

    void removeWorkspace(Workspace ws);

    /** Removes the local worktree, local branch, and remote {@code wisp/issue-*} branch. */
    void deleteBranch(IssueRef issue, String branch, String account);
}
