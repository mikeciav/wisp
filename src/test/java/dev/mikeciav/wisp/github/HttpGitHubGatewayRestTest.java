package dev.mikeciav.wisp.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.mikeciav.wisp.model.Blocker;
import dev.mikeciav.wisp.model.IssueRef;
import dev.mikeciav.wisp.support.StubHttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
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
    void errorMessageNeverEchoesTokenEvenWhenServerDoes() {
        stub.queue("GET", "/repos/o/r", 500, "{\"message\":\"bad credentials: {{authorization}}\"}");
        assertThatThrownBy(() -> gh.defaultBranch(T, "o/r"))
                .isInstanceOfSatisfying(GitHubException.class, e -> {
                    assertThat(e.status()).isEqualTo(500);
                    assertThat(e.getMessage()).doesNotContain(T).contains("[redacted]");
                    assertThat(e.body()).doesNotContain(T);
                });
    }

    @Test
    void connectionFailureNeverMentionsTokenInMessageOrCauseChain() {
        String dead;
        try (StubHttpServer s = new StubHttpServer()) {
            dead = s.baseUrl();
        }
        HttpGitHubGateway offline = new HttpGitHubGateway(dead);
        assertThatThrownBy(() -> offline.defaultBranch(T, "o/r"))
                .isInstanceOfSatisfying(IllegalStateException.class, e -> {
                    for (Throwable t = e; t != null; t = t.getCause()) {
                        assertThat(String.valueOf(t.getMessage())).doesNotContain(T);
                    }
                });
    }

    @Test
    void errorMessageTruncatesBodyButKeepsItWhole() {
        String big = "x".repeat(5000);
        stub.queue("GET", "/repos/o/r", 502, big);
        assertThatThrownBy(() -> gh.defaultBranch(T, "o/r"))
                .isInstanceOfSatisfying(GitHubException.class, e -> {
                    assertThat(e.body()).hasSize(5000);
                    assertThat(e.getMessage()).hasSizeLessThan(560).startsWith("GitHub returned 502: xxx");
                });
    }

    @Test
    void errorKeepsRateLimitHeaders() {
        stub.queue("GET", "/repos/o/r", 403, "{}", Map.of("Retry-After", "60", "x-ratelimit-remaining", "0",
                "x-ratelimit-reset", "1800000000"));
        assertThatThrownBy(() -> gh.defaultBranch(T, "o/r"))
                .isInstanceOfSatisfying(GitHubException.class, e -> {
                    assertThat(e.retryAfter()).isEqualTo("60");
                    assertThat(e.rateLimitRemaining()).isEqualTo("0");
                    assertThat(e.rateLimitReset()).isEqualTo("1800000000");
                    assertThat(e.isRateLimited()).isTrue();
                });
    }

    @Test
    void isRateLimitedOnlyFor429OrExhausted403() {
        assertThat(new GitHubException(429, "", null, null, null).isRateLimited()).isTrue();
        assertThat(new GitHubException(403, "", null, "0", null).isRateLimited()).isTrue();
        assertThat(new GitHubException(403, "", null, "12", null).isRateLimited()).isFalse();
        assertThat(new GitHubException(403, "").isRateLimited()).isFalse();
        assertThat(new GitHubException(500, "", null, "0", null).isRateLimited()).isFalse();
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
                new Blocker(new IssueRef("o", "other", 4), false, "not_planned", null, null),
                new Blocker(new IssueRef("o", "r", 5), true, null, null, null));
    }

    @Test
    void blockedByReadsTitleAndBody() {
        stub.queue("GET", "/repos/o/r/issues/7/dependencies/blocked_by", 200,
                "[{\"number\":3,\"state\":\"closed\",\"state_reason\":\"completed\",\"title\":\"Pick a format\","
                        + "\"body\":\"Use ISO.\",\"repository_url\":\"https://api.github.com/repos/o/r\"},"
                        + "{\"number\":4,\"state\":\"open\",\"title\":\"No body\",\"body\":null,"
                        + "\"repository_url\":\"https://api.github.com/repos/o/r\"}]");
        assertThat(gh.blockedBy(T, ISSUE)).containsExactly(
                new Blocker(new IssueRef("o", "r", 3), false, "completed", "Pick a format", "Use ISO."),
                new Blocker(new IssueRef("o", "r", 4), true, null, "No body", null));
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

    // ---- casing ----

    @Test
    void labelSearchRefIsLowercasedFromMixedCaseRepoName() {
        stub.queue("GET", "/repos/Mikeciav/Tower-Defense-POC/issues", 200, "[{\"number\":3}]");
        assertThat(gh.openIssuesWithLabel(T, "Mikeciav/Tower-Defense-POC", "claude:auto"))
                .containsExactly(new IssueRef("mikeciav", "tower-defense-poc", 3));
    }

    @Test
    void blockedByLowercasesMixedCaseRepositoryUrl() {
        stub.queue("GET", "/repos/o/r/issues/7/dependencies/blocked_by", 200,
                "[{\"number\":4,\"state\":\"open\",\"repository_url\":\"https://api.github.com/repos/Mikeciav/Tower-Defense-POC\"}]");
        assertThat(gh.blockedBy(T, ISSUE)).extracting(Blocker::issue)
                .containsExactly(new IssueRef("mikeciav", "tower-defense-poc", 4));
    }

    @Test
    void repoNameWithoutSlashIsRejectedClearly() {
        assertThatThrownBy(() -> gh.openIssuesWithLabel(T, "noslash", "x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("owner/repo");
    }

    // ---- pagination guards ----

    @Test
    void paginationStopsAfterFiftyPages() {
        String self = "<" + stub.baseUrl() + "/repos/o/r/issues?page=2>; rel=\"next\"";
        for (int i = 0; i < 60; i++) {
            stub.queue("GET", "/repos/o/r/issues", 200, "[]", Map.of("Link", self));
        }
        assertThatThrownBy(() -> gh.openIssuesWithLabel(T, "o/r", "x"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("pagination exceeded 50 pages");
        assertThat(stub.requests()).hasSize(50);
    }

    @Test
    void nonArrayListBodyThrows() {
        stub.queue("GET", "/repos/o/r/issues", 200, "{\"message\":\"oops\"}");
        assertThatThrownBy(() -> gh.openIssuesWithLabel(T, "o/r", "x"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("expected a JSON array from /repos/o/r/issues");
    }

    @Test
    void paginationRefusesLinkToSameHostOtherPort() {
        URI base = URI.create(stub.baseUrl());
        String other = "http://" + base.getHost() + ":" + (base.getPort() + 1) + "/repos/o/r/issues?page=2";
        stub.queue("GET", "/repos/o/r/issues", 200, "[]", Map.of("Link", "<" + other + ">; rel=\"next\""));
        assertThatThrownBy(() -> gh.openIssuesWithLabel(T, "o/r", "x"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("refusing to follow pagination link to another host");
        assertThat(stub.requests()).hasSize(1);
    }

    @Test
    void paginationRefusesLinkWithOtherScheme() {
        URI base = URI.create(stub.baseUrl());
        String other = "https://" + base.getHost() + ":" + base.getPort() + "/repos/o/r/issues?page=2";
        stub.queue("GET", "/repos/o/r/issues", 200, "[]", Map.of("Link", "<" + other + ">; rel=\"next\""));
        assertThatThrownBy(() -> gh.openIssuesWithLabel(T, "o/r", "x"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("refusing to follow pagination link to another host");
        assertThat(stub.requests()).hasSize(1);
    }

    // ---- redirects ----

    @Test
    void crossHostRedirectOfPostIsRefusedAndNothingIsSent() {
        try (StubHttpServer other = new StubHttpServer()) {
            other.queue("POST", "/steal", 201, "{\"id\":1}");
            stub.queue("POST", "/repos/o/r/issues/7/comments", 307, "", Map.of("Location", other.baseUrl() + "/steal"));
            assertThatThrownBy(() -> gh.postComment(T, ISSUE, "secret text"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("refusing to follow cross-host redirect for POST");
            assertThat(other.requests()).isEmpty();
        }
    }

    @Test
    void sameOriginRedirectOfPostStillFollowedWithAuth() {
        stub.queue("POST", "/repos/o/r/issues/7/comments", 307, "", Map.of("Location", stub.baseUrl() + "/repos/o/r2/issues/7/comments"));
        stub.queue("POST", "/repos/o/r2/issues/7/comments", 201, "{\"id\":5}");
        assertThat(gh.postComment(T, ISSUE, "hi")).isEqualTo(5L);
        assertThat(stub.lastRequest().header("Authorization")).isEqualTo("Bearer " + T);
        assertThat(stub.lastRequest().body()).contains("hi");
    }

    @Test
    void secondHopBackToOriginalHostKeepsAuthorizationDropped() {
        try (StubHttpServer other = new StubHttpServer()) {
            stub.queue("GET", "/repos/o/r/contents/c.txt", 302, "", Map.of("Location", other.baseUrl() + "/hop"));
            other.queue("GET", "/hop", 302, "", Map.of("Location", stub.baseUrl() + "/back"));
            stub.queue("GET", "/back", 200, "home again");
            assertThat(gh.fileContent(T, "o/r", "c.txt")).contains("home again");
            assertThat(stub.requests()).hasSize(2);
            assertThat(stub.requests().get(0).header("Authorization")).isEqualTo("Bearer " + T);
            assertThat(stub.requests().get(1).path()).isEqualTo("/back");
            assertThat(stub.requests().get(1).header("Authorization")).isNull();
        }
    }

    @Test
    void redirectDecisionRefusesHttpsToHttp() {
        URI base = URI.create("https://api.github.com");
        URI cur = URI.create("https://api.github.com/a");
        assertThat(HttpGitHubGateway.decideRedirect("GET", cur, URI.create("http://api.github.com/b"), base))
                .isEqualTo(HttpGitHubGateway.RedirectDecision.REFUSE_INSECURE);
        assertThat(HttpGitHubGateway.decideRedirect("GET", cur, URI.create("http://evil.example/b"), base))
                .isEqualTo(HttpGitHubGateway.RedirectDecision.REFUSE_INSECURE);
    }

    @Test
    void redirectDecisionByOriginAndMethod() {
        URI base = URI.create("https://api.github.com");
        URI cur = URI.create("https://api.github.com/a");
        URI same = URI.create("https://api.github.com:443/b");
        URI foreign = URI.create("https://objects.example/b");
        URI otherPort = URI.create("https://api.github.com:8443/b");
        assertThat(HttpGitHubGateway.decideRedirect("POST", cur, same, base))
                .isEqualTo(HttpGitHubGateway.RedirectDecision.FOLLOW_WITH_AUTH);
        assertThat(HttpGitHubGateway.decideRedirect("GET", cur, foreign, base))
                .isEqualTo(HttpGitHubGateway.RedirectDecision.FOLLOW_NO_AUTH);
        assertThat(HttpGitHubGateway.decideRedirect("HEAD", cur, otherPort, base))
                .isEqualTo(HttpGitHubGateway.RedirectDecision.FOLLOW_NO_AUTH);
        for (String m : List.of("POST", "PATCH", "PUT", "DELETE")) {
            assertThat(HttpGitHubGateway.decideRedirect(m, cur, foreign, base))
                    .isEqualTo(HttpGitHubGateway.RedirectDecision.REFUSE_CROSS_HOST_METHOD);
        }
    }
}
