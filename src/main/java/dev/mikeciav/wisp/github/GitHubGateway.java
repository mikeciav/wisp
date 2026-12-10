package dev.mikeciav.wisp.github;

import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.IssueComment;
import dev.mikeciav.wisp.model.IssueRef;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** GitHub access. Every call takes the token, so one gateway serves every account. */
public interface GitHubGateway {

    record Issue(IssueRef ref, String title, String body, boolean open, Set<String> labels) {}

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

    int openPullRequest(String token, String repoFullName, String head, String base, String title, String body);

    /** Returns the raw JSON of {@code data}; throws on {@code errors}. */
    String graphql(String token, String query, Map<String, Object> variables);
}
