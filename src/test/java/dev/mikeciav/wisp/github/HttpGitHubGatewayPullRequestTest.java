package dev.mikeciav.wisp.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mikeciav.wisp.support.StubHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpGitHubGatewayPullRequestTest {

    private static final String T = "tok-123";
    private static final ObjectMapper JSON = new ObjectMapper();

    private StubHttpServer stub;
    private HttpGitHubGateway gh;

    @BeforeEach
    void setUp() {
        stub = new StubHttpServer();
        gh = new HttpGitHubGateway(stub.baseUrl());
    }

    @AfterEach
    void tearDown() {
        stub.close();
    }

    @Test
    void openPullRequestSendsDraftFlag() throws Exception {
        stub.queue("POST", "/repos/o/r/pulls", 201, "{\"number\":42}");
        assertThat(gh.openPullRequest(T, "o/r", "wisp/issue-7", "main", "Title", "Body", true)).isEqualTo(42);
        JsonNode body = JSON.readTree(stub.lastRequest().body());
        assertThat(body.path("draft").asBoolean()).isTrue();
        assertThat(stub.lastRequest().body()).contains("\"draft\":true");
        assertThat(body.path("head").asText()).isEqualTo("wisp/issue-7");
        assertThat(body.path("base").asText()).isEqualTo("main");
        assertThat(body.path("title").asText()).isEqualTo("Title");
        assertThat(body.path("body").asText()).isEqualTo("Body");
    }

    @Test
    void getPullRequestMapsStateMergedDraftAndHead() {
        stub.queue("GET", "/repos/o/r/pulls/42", 200,
                "{\"number\":42,\"state\":\"closed\",\"merged\":true,\"draft\":false,"
                        + "\"head\":{\"sha\":\"abc123\",\"ref\":\"wisp/issue-7\"}}");
        GitHubGateway.PullRequestDetails pr = gh.getPullRequest(T, "o/r", 42);
        assertThat(pr).isEqualTo(new GitHubGateway.PullRequestDetails(
                42, "closed", true, false, "abc123", "wisp/issue-7"));
    }

    @Test
    void openPullRequestForBranchFindsOpenPr() {
        stub.queue("GET", "/repos/o/r/pulls", 200,
                "[{\"number\":5,\"node_id\":\"PR_abc\",\"draft\":true,\"title\":\"[In Progress] x\"},"
                        + "{\"number\":6,\"node_id\":\"PR_def\",\"draft\":false,\"title\":\"other\"}]");
        GitHubGateway.PullRequest pr = gh.openPullRequestForBranch(T, "o/r", "wisp/issue-7").orElseThrow();
        assertThat(pr).isEqualTo(new GitHubGateway.PullRequest(5, "PR_abc", true, "[In Progress] x"));
        String query = stub.lastRequest().rawQuery();
        assertThat(query).contains("head=o%3Awisp%2Fissue-7").contains("state=open");
    }

    @Test
    void openPullRequestForBranchEmptyWhenNone() {
        stub.queue("GET", "/repos/o/r/pulls", 200, "[]");
        assertThat(gh.openPullRequestForBranch(T, "o/r", "wisp/issue-7")).isEmpty();
        assertThat(stub.lastRequest().rawQuery()).contains("head=o%3Awisp%2Fissue-7").contains("state=open");
    }

    @Test
    void updatePullRequestPatchesTitleAndBody() throws Exception {
        stub.queue("PATCH", "/repos/o/r/pulls/5", 200, "{}");
        gh.updatePullRequest(T, "o/r", 5, "New title", "New body");
        JsonNode body = JSON.readTree(stub.lastRequest().body());
        assertThat(body.path("title").asText()).isEqualTo("New title");
        assertThat(body.path("body").asText()).isEqualTo("New body");
    }

    @Test
    void markReadyForReviewSendsMutationWithVariables() throws Exception {
        stub.queue("POST", "/graphql", 200,
                "{\"data\":{\"markPullRequestReadyForReview\":{\"pullRequest\":{\"isDraft\":false}}}}");
        gh.markReadyForReview(T, "PR_abc\"x");
        StubHttpServer.Recorded r = stub.lastRequest();
        assertThat(r.header("Authorization")).isEqualTo("Bearer " + T);
        JsonNode body = JSON.readTree(r.body());
        assertThat(body.path("query").asText()).isEqualTo(
                "mutation($id:ID!){markPullRequestReadyForReview(input:{pullRequestId:$id}){pullRequest{isDraft}}}");
        assertThat(body.path("query").asText()).doesNotContain("PR_abc");
        assertThat(body.path("variables").path("id").asText()).isEqualTo("PR_abc\"x");
    }

    @Test
    void markReadyForReviewThrowsOnGraphqlErrors() {
        stub.queue("POST", "/graphql", 200,
                "{\"errors\":[{\"message\":\"Could not resolve token " + T + " here\"}],\"data\":null}");
        assertThatThrownBy(() -> gh.markReadyForReview(T, "PR_abc"))
                .isInstanceOfSatisfying(GitHubException.class, e -> {
                    assertThat(e.getMessage()).doesNotContain(T).contains("Could not resolve token [redacted] here");
                    assertThat(e.body()).doesNotContain(T);
                });
    }

    @Test
    void markReadyForReviewReportsGraphqlRateLimit() {
        stub.queue("POST", "/graphql", 200,
                "{\"errors\":[{\"type\":\"RATE_LIMITED\",\"message\":\"API rate limit exceeded\"}]}");
        assertThatThrownBy(() -> gh.markReadyForReview(T, "PR_abc"))
                .isInstanceOfSatisfying(GitHubException.class, e -> assertThat(e.isRateLimited()).isTrue());
    }

    @Test
    void markReadyForReviewThrowsWhenStillDraft() {
        stub.queue("POST", "/graphql", 200,
                "{\"data\":{\"markPullRequestReadyForReview\":{\"pullRequest\":{\"isDraft\":true}}}}");
        assertThatThrownBy(() -> gh.markReadyForReview(T, "PR_abc")).isInstanceOf(GitHubException.class);
    }

    @Test
    void markReadyForReviewThrowsOnHttpError() {
        stub.queue("POST", "/graphql", 502, "{\"message\":\"bad gateway\"}");
        assertThatThrownBy(() -> gh.markReadyForReview(T, "PR_abc"))
                .isInstanceOfSatisfying(GitHubException.class, e -> assertThat(e.status()).isEqualTo(502));
    }
}
