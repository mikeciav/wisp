package dev.mikeciav.wisp.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.support.StubHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpGitHubGatewayRestTest {

    private static final String T = "tok-123";
    private static final IssueRef ISSUE = new IssueRef("o", "r", 7);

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
    void sendsAuthVersionAndUserAgentHeaders() {
        stub.queue("GET", "/user", 200, "{\"login\":\"mike\"}");
        assertThat(gh.viewerLogin(T)).isEqualTo("mike");
        StubHttpServer.Recorded r = stub.lastRequest();
        assertThat(r.header("Authorization")).isEqualTo("Bearer " + T);
        assertThat(r.header("X-GitHub-Api-Version")).isEqualTo("2022-11-28");
        assertThat(r.header("User-Agent")).isEqualTo("wisp");
    }

    @Test
    void errorCarriesStatusAndNoToken() {
        stub.queue("GET", "/repos/o/r", 500, "{\"message\":\"boom\"}");
        assertThatThrownBy(() -> gh.defaultBranch(T, "o/r"))
                .isInstanceOfSatisfying(GitHubException.class, e -> {
                    assertThat(e.status()).isEqualTo(500);
                    assertThat(e.getMessage()).doesNotContain(T);
                });
    }

    @Test
    void defaultBranchParsed() {
        stub.queue("GET", "/repos/o/r", 200, "{\"default_branch\":\"trunk\"}");
        assertThat(gh.defaultBranch(T, "o/r")).isEqualTo("trunk");
    }

    @Test
    void labelSearchSkipsPullRequestsAndPaginates() {
        String next = "<" + stub.baseUrl() + "/repos/o/r/issues?labels=claude%3Aauto&state=open&per_page=100&page=2>; rel=\"next\"";
        stub.queue("GET", "/repos/o/r/issues", 200, "[{\"number\":1},{\"number\":2,\"pull_request\":{}}]",
                Map.of("Link", next));
        stub.queue("GET", "/repos/o/r/issues", 200, "[{\"number\":3}]");

        List<IssueRef> result = gh.openIssuesWithLabel(T, "o/r", "claude:auto");

        assertThat(result).containsExactly(new IssueRef("o", "r", 1), new IssueRef("o", "r", 3));
        List<StubHttpServer.Recorded> reqs = stub.requests();
        assertThat(reqs).hasSize(2);
        assertThat(reqs.get(0).rawQuery()).contains("labels=claude%3Aauto").contains("state=open").contains("per_page=100");
        assertThat(reqs.get(1).rawQuery()).contains("page=2");
        assertThat(reqs.get(1).header("Authorization")).isEqualTo("Bearer " + T);
    }

    @Test
    void getIssueMapsFields() {
        stub.queue("GET", "/repos/o/r/issues/7", 200,
                "{\"title\":\"T\",\"body\":null,\"state\":\"open\",\"labels\":[{\"name\":\"a\"},{\"name\":\"b\"}]}");
        GitHubGateway.Issue i = gh.getIssue(T, ISSUE);
        assertThat(i.title()).isEqualTo("T");
        assertThat(i.body()).isEmpty();
        assertThat(i.open()).isTrue();
        assertThat(i.labels()).containsExactlyInAnyOrder("a", "b");
    }

    @Test
    void listCommentsPaginatesAndMaps() {
        String next = "<" + stub.baseUrl() + "/repos/o/r/issues/7/comments?page=2>; rel=\"next\"";
        stub.queue("GET", "/repos/o/r/issues/7/comments", 200,
                "[{\"id\":1,\"user\":{\"login\":\"a\"},\"body\":\"x\",\"created_at\":\"2026-01-01T00:00:00Z\"}]",
                Map.of("Link", next));
        stub.queue("GET", "/repos/o/r/issues/7/comments", 200,
                "[{\"id\":2,\"user\":{\"login\":\"b\"},\"body\":\"y\",\"created_at\":\"2026-01-02T00:00:00Z\"}]");
        var comments = gh.listComments(T, ISSUE);
        assertThat(comments).extracting("id").containsExactly(1L, 2L);
        assertThat(comments.get(1).authorLogin()).isEqualTo("b");
    }

    @Test
    void postCommentReturnsIdAndSendsBody() throws Exception {
        stub.queue("POST", "/repos/o/r/issues/7/comments", 201, "{\"id\":99}");
        assertThat(gh.postComment(T, ISSUE, "hello")).isEqualTo(99L);
        assertThat(new ObjectMapper().readTree(stub.lastRequest().body()).path("body").asText()).isEqualTo("hello");
    }

    @Test
    void blockedByMapsStateReason() {
        stub.queue("GET", "/repos/o/r/issues/7/dependencies/blocked_by", 200,
                "[{\"number\":4,\"state\":\"closed\",\"state_reason\":\"not_planned\","
                        + "\"repository_url\":\"https://api.github.com/repos/o/other\"},"
                        + "{\"number\":5,\"state\":\"open\",\"state_reason\":null,"
                        + "\"repository_url\":\"https://api.github.com/repos/o/r\"}]");
        assertThat(gh.blockedBy(T, ISSUE)).containsExactly(
                new Blocker(new IssueRef("o", "other", 4), false, "not_planned"),
                new Blocker(new IssueRef("o", "r", 5), true, null));
    }

    @Test
    void writeAccessTrueForAdminAndWrite_falseForReadAnd404() {
        String p = "/repos/o/r/collaborators/";
        stub.queue("GET", p + "a/permission", 200, "{\"permission\":\"admin\"}");
        stub.queue("GET", p + "w/permission", 200, "{\"permission\":\"write\"}");
        stub.queue("GET", p + "r/permission", 200, "{\"permission\":\"read\"}");
        stub.queue("GET", p + "n/permission", 404, "{\"message\":\"Not Found\"}");
        assertThat(gh.hasWriteAccess(T, "o/r", "a")).isTrue();
        assertThat(gh.hasWriteAccess(T, "o/r", "w")).isTrue();
        assertThat(gh.hasWriteAccess(T, "o/r", "r")).isFalse();
        assertThat(gh.hasWriteAccess(T, "o/r", "n")).isFalse();
    }

    @Test
    void fileContentReturnsRawAndSendsRawAccept() {
        stub.queue("GET", "/repos/o/r/contents/.wisp.yml", 200, "key: value\n");
        assertThat(gh.fileContent(T, "o/r", ".wisp.yml")).contains("key: value\n");
        assertThat(stub.lastRequest().header("Accept")).isEqualTo("application/vnd.github.raw+json");
    }

    @Test
    void fileContent404IsEmpty() {
        stub.queue("GET", "/repos/o/r/contents/.wisp.yml", 404, "{\"message\":\"Not Found\"}");
        assertThat(gh.fileContent(T, "o/r", ".wisp.yml")).isEqualTo(Optional.empty());
    }

    @Test
    void addLabelPostsLabels() throws Exception {
        stub.queue("POST", "/repos/o/r/issues/7/labels", 200, "[]");
        gh.addLabel(T, ISSUE, "claude:working");
        JsonNode body = new ObjectMapper().readTree(stub.lastRequest().body());
        assertThat(body.path("labels").get(0).asText()).isEqualTo("claude:working");
    }

    @Test
    void removeLabel404Ignored() {
        stub.queue("DELETE", "/repos/o/r/issues/7/labels/claude%3Aworking", 404, "{\"message\":\"Label does not exist\"}");
        gh.removeLabel(T, ISSUE, "claude:working");
        assertThat(stub.lastRequest().method()).isEqualTo("DELETE");
    }

    @Test
    void removeLabelOtherErrorThrows() {
        stub.queue("DELETE", "/repos/o/r/issues/7/labels/x", 403, "{}");
        assertThatThrownBy(() -> gh.removeLabel(T, ISSUE, "x")).isInstanceOf(GitHubException.class);
    }

    @Test
    void ensureLabelAlreadyExistsIgnored() {
        stub.queue("POST", "/repos/o/r/labels", 422,
                "{\"message\":\"Validation Failed\",\"errors\":[{\"code\":\"already_exists\"}]}");
        gh.ensureLabel(T, "o/r", "claude:auto", "ededed");
        assertThat(stub.lastRequest().body()).contains("claude:auto").contains("ededed");
    }

    @Test
    void ensureLabelOtherErrorThrows() {
        stub.queue("POST", "/repos/o/r/labels", 422, "{\"message\":\"Validation Failed\"}");
        assertThatThrownBy(() -> gh.ensureLabel(T, "o/r", "x", "ededed")).isInstanceOf(GitHubException.class);
    }

    @Test
    void openPullRequestReturnsNumber() throws Exception {
        stub.queue("POST", "/repos/o/r/pulls", 201, "{\"number\":42}");
        assertThat(gh.openPullRequest(T, "o/r", "wisp/issue-7", "main", "Title", "Body")).isEqualTo(42);
        JsonNode body = new ObjectMapper().readTree(stub.lastRequest().body());
        assertThat(body.path("head").asText()).isEqualTo("wisp/issue-7");
        assertThat(body.path("base").asText()).isEqualTo("main");
        assertThat(body.path("title").asText()).isEqualTo("Title");
        assertThat(body.path("body").asText()).isEqualTo("Body");
    }

    @Test
    void paginationRefusesLinkToAnotherHost() {
        stub.queue("GET", "/repos/o/r/issues", 200, "[]",
                Map.of("Link", "<http://evil.example/steal?page=2>; rel=\"next\""));
        assertThatThrownBy(() -> gh.openIssuesWithLabel(T, "o/r", "x"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("refusing to follow pagination link to another host");
        assertThat(stub.requests()).hasSize(1);
    }

    @Test
    void fileContentFollowsRedirect() {
        stub.queue("GET", "/repos/o/r/contents/a.txt", 302, "", Map.of("Location", stub.baseUrl() + "/blob/a"));
        stub.queue("GET", "/blob/a", 200, "hello");
        assertThat(gh.fileContent(T, "o/r", "a.txt")).contains("hello");
    }

    @Test
    void crossHostRedirectDropsAuthorization() {
        try (StubHttpServer other = new StubHttpServer()) {
            other.queue("GET", "/blob/b", 200, "elsewhere");
            stub.queue("GET", "/repos/o/r/contents/b.txt", 302, "", Map.of("Location", other.baseUrl() + "/blob/b"));
            assertThat(gh.fileContent(T, "o/r", "b.txt")).contains("elsewhere");
            assertThat(stub.lastRequest().header("Authorization")).isEqualTo("Bearer " + T);
            assertThat(other.requests()).hasSize(1);
            assertThat(other.lastRequest().header("Authorization")).isNull();
        }
    }

    @Test
    void tooManyRedirectsThrow() {
        for (int i = 0; i < 5; i++) {
            stub.queue("GET", "/repos/o/r/contents/loop.txt", 302, "", Map.of("Location", stub.baseUrl() + "/repos/o/r/contents/loop.txt"));
        }
        assertThatThrownBy(() -> gh.fileContent(T, "o/r", "loop.txt"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("too many redirects");
        assertThat(stub.requests()).hasSize(4);
    }
}
