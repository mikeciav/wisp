package dev.mikeciav.wisp.github;

import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.IssueComment;
import dev.mikeciav.wisp.model.IssueRef;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/** GitHub access. Every call takes the token, so one gateway serves every account. */
public interface GitHubGateway {

    record Issue(IssueRef ref, String title, String body, boolean open, Set<String> labels) {}

    /**
     * One card on the board. {@code issue} is lowercased like every ref the gateway builds;
     * {@code status} is null when the Status field is unset.
     */
    record ProjectItem(long itemId, IssueRef issue, boolean open, String status) {}

    String viewerLogin(String token);

    String defaultBranch(String token, String repoFullName);

    List<IssueRef> openIssuesWithLabel(String token, String repoFullName, String label);

    Issue getIssue(String token, IssueRef issue);

    List<IssueComment> listComments(String token, IssueRef issue);

    long postComment(String token, IssueRef issue, String body);

    List<Blocker> blockedBy(String token, IssueRef issue);

    boolean hasWriteAccess(String token, String repoFullName, String login);

    Optional<String> fileContent(String token, String repoFullName, String path);

    void addLabel(String token, IssueRef issue, String label);

    void removeLabel(String token, IssueRef issue, String label);

    void ensureLabel(String token, String repoFullName, String name, String color);

    /** An open pull request; {@code nodeId} is the GraphQL global ID. */
    record PullRequest(int number, String nodeId, boolean draft, String title) {}

    /** Current state of a pull request returned by {@code GET /repos/{owner}/{repo}/pulls/{number}}. */
    record PullRequestDetails(int number, String state, boolean merged, boolean draft, String headSha, String headRef) {}

    /** Opens a pull request (a draft when {@code draft}) and returns its number. */
    int openPullRequest(String token, String repoFullName, String head, String base, String title, String body,
                        boolean draft);

    /** Fetches a pull request by number. */
    PullRequestDetails getPullRequest(String token, String repoFullName, int number);

    /** The open pull request whose head is {@code branch} in the repo's own owner, or empty. */
    Optional<PullRequest> openPullRequestForBranch(String token, String repoFullName, String branch);

    void updatePullRequest(String token, String repoFullName, int number, String title, String body);

    /**
     * Marks a draft pull request ready for review. REST has no endpoint for this, so it is the only
     * GraphQL call in Wisp.
     */
    void markReadyForReview(String token, String pullRequestNodeId);

    /** Looks up the Status field and its options on a user-owned Projects v2 board (REST). */
    ProjectMeta projectMeta(String token, String owner, int number, String statusField);

    /**
     * Every Issue item on the board (drafts and PRs are skipped), in one pass over the board.
     * Callers should fetch this once per poll and reuse it: each call pages the whole board.
     * {@link #projectIssuesWithStatus} and {@link #projectItemId} are filters over it and each cost one pass.
     */
    List<ProjectItem> projectItems(String token, ProjectMeta meta);

    /** Open issues on the board whose Status is {@code statusName}; drafts and PRs are skipped. One board pass. */
    List<IssueRef> projectIssuesWithStatus(String token, ProjectMeta meta, String statusName);

    /** The board item ID for an issue, or empty if the issue is not on the board. One board pass. */
    Optional<Long> projectItemId(String token, ProjectMeta meta, IssueRef issue);

    /** Sets the item's Status to {@code statusName}. */
    void setProjectStatus(String token, ProjectMeta meta, long itemId, String statusName);
}
