package dev.mikeciav.wisp.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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

class HttpGitHubGatewayProjectTest {

    private static final String T = "tok-123";
    private static final String BASE = "/users/mikeciav/projectsV2/1";
    private static final long STATUS_FIELD = 456853983L;
    private static final ProjectMeta META = new ProjectMeta("mikeciav", 1, STATUS_FIELD,
            Map.of("Ready for Claude", "aaa11111", "In progress", "47fc9ee4", "In review", "bbb22222",
                    "Done", "98236657"));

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

    private static String item(long id, String contentType, String repo, int number, String state, String status) {
        return "{\"id\":" + id + ",\"content_type\":\"" + contentType + "\",\"content\":{\"number\":" + number
                + ",\"state\":\"" + state + "\",\"repository_url\":\"https://api.github.com/repos/" + repo + "\"},"
                + "\"fields\":[{\"id\":" + STATUS_FIELD + ",\"name\":\"Status\",\"data_type\":\"single_select\","
                + "\"value\":{\"id\":\"x\",\"name\":{\"raw\":\"" + status + "\",\"html\":\"" + status + "\"}}}]}";
    }

    @Test
    void projectMetaMapsOptions() {
        stub.queue("GET", BASE + "/fields", 200, "[{\"id\":1,\"name\":\"Title\",\"data_type\":\"title\"},"
                + "{\"id\":" + STATUS_FIELD + ",\"name\":\"Status\",\"data_type\":\"single_select\",\"options\":["
                + "{\"id\":\"47fc9ee4\",\"name\":{\"raw\":\"In progress\",\"html\":\"In progress\"}},"
                + "{\"id\":\"98236657\",\"name\":{\"raw\":\"Done\",\"html\":\"Done\"}}]}]");
        ProjectMeta m = gh.projectMeta(T, "mikeciav", 1, "Status");
        assertThat(m.statusFieldId()).isEqualTo(STATUS_FIELD);
        assertThat(m.optionIdsByName()).containsEntry("In progress", "47fc9ee4").containsEntry("Done", "98236657");
        assertThat(m.owner()).isEqualTo("mikeciav");
        assertThat(m.number()).isEqualTo(1);
    }

    @Test
    void projectMetaMissingFieldThrows() {
        stub.queue("GET", BASE + "/fields", 200, "[{\"id\":1,\"name\":\"Title\",\"data_type\":\"title\"}]");
        assertThatThrownBy(() -> gh.projectMeta(T, "mikeciav", 1, "Status"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Status");
    }

    @Test
    void projectIssuesFilterByStatusSkipDraftsAndPaginate() {
        String next = stub.baseUrl() + BASE + "/items?fields=" + STATUS_FIELD + "&per_page=100&after=p2";
        stub.queue("GET", BASE + "/items", 200,
                "[" + item(1, "DraftIssue", "o/r", 0, "open", "Ready for Claude") + ","
                        + item(2, "Issue", "o/r", 2, "closed", "Ready for Claude") + "]",
                Map.of("Link", "<" + next + ">; rel=\"next\""));
        stub.queue("GET", BASE + "/items", 200,
                "[" + item(3, "Issue", "mikeciav/tower-defense-poc", 3, "open", "Ready for Claude") + ","
                        + item(4, "Issue", "o/r", 4, "open", "In progress") + "]");
        List<IssueRef> result = gh.projectIssuesWithStatus(T, META, "Ready for Claude");
        assertThat(result).containsExactly(new IssueRef("mikeciav", "tower-defense-poc", 3));
        assertThat(stub.requests()).hasSize(2);
        assertThat(stub.requests().get(0).rawQuery()).contains("fields=" + STATUS_FIELD);
    }

    @Test
    void projectItemIdFindsMatchingIssueCaseInsensitively() {
        stub.queue("GET", BASE + "/items", 200,
                "[" + item(10, "Issue", "o/other", 5, "open", "Done") + ","
                        + item(11, "Issue", "Mikeciav/Tower-Defense-POC", 5, "open", "Done") + "]");
        assertThat(gh.projectItemId(T, META, new IssueRef("mikeciav", "tower-defense-poc", 5)))
                .isEqualTo(Optional.of(11L));
    }

    @Test
    void projectItemIdEmptyWhenNotOnBoard() {
        stub.queue("GET", BASE + "/items", 200, "[" + item(10, "Issue", "o/r", 5, "open", "Done") + "]");
        assertThat(gh.projectItemId(T, META, new IssueRef("o", "r", 6))).isEmpty();
    }

    @Test
    void setStatusSendsOptionId() throws Exception {
        stub.queue("PATCH", BASE + "/items/77", 200, "{\"id\":77}");
        gh.setProjectStatus(T, META, 77L, "In review");
        StubHttpServer.Recorded r = stub.lastRequest();
        assertThat(r.method()).isEqualTo("PATCH");
        assertThat(r.path()).isEqualTo(BASE + "/items/77");
        JsonNode body = new ObjectMapper().readTree(r.body());
        assertThat(body.path("fields")).hasSize(1);
        assertThat(body.path("fields").get(0).path("id").asLong()).isEqualTo(STATUS_FIELD);
        assertThat(body.path("fields").get(0).path("value").asText()).isEqualTo("bbb22222");
    }

    @Test
    void setStatusUnknownNameThrows() {
        assertThatThrownBy(() -> gh.setProjectStatus(T, META, 77L, "Nope"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Nope");
        assertThat(stub.requests()).isEmpty();
    }
}
