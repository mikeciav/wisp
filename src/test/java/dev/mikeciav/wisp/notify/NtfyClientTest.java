package dev.mikeciav.wisp.notify;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import dev.mikeciav.wisp.config.AccountProperties;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.support.StubHttpServer;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NtfyClientTest {

    private static final String GH_TOKEN = "ghp_supersecretvalue123";

    @TempDir
    Path dir;

    private NtfyActivitiesHolder holder(String baseUrl, String topic) throws Exception {
        Path gh = Files.writeString(dir.resolve("gh"), GH_TOKEN + "\n");
        Path claude = Files.writeString(dir.resolve("claude"), "sk-ant-claudesecret456\n");
        var accounts = Map.of("mike", new AccountProperties(gh, claude, topic, List.of("o/r"), null));
        var props = new WispProperties(null, accounts, null, null, new WispProperties.Ntfy(baseUrl), null);
        return new NtfyActivitiesHolder(new NotifyActivitiesImpl(new NtfyClient(props, new AccountRegistry(props))));
    }

    private record NtfyActivitiesHolder(NotifyActivities activities) {}

    @Test
    void postsToAccountTopicWithHeaders() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 200, "{}");
            holder(stub.baseUrl() + "/", "wisp-mike").activities()
                    .notify("mike", "Done", "PR is ready", "https://github.com/o/r/pull/1");
            var r = stub.lastRequest();
            assertThat(r.method()).isEqualTo("POST");
            assertThat(r.path()).isEqualTo("/wisp-mike");
            assertThat(r.body()).isEqualTo("PR is ready");
            assertThat(r.header("Title")).isEqualTo("Done");
            assertThat(r.header("Click")).isEqualTo("https://github.com/o/r/pull/1");
        }
    }

    @Test
    void serverErrorIsSwallowed() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 500, "{}");
            var h = holder(stub.baseUrl(), "wisp-mike");
            assertThatCode(() -> h.activities().notify("mike", "t", "m", null)).doesNotThrowAnyException();
            assertThat(stub.requests()).hasSize(1);
        }
    }

    @Test
    void nonAsciiTitleIsEncoded() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 200, "{}");
            holder(stub.baseUrl(), "wisp-mike").activities().notify("mike", "Café\r\nX-Evil: 1", "m", null);
            String expected = "=?UTF-8?B?"
                    + Base64.getEncoder().encodeToString("CaféX-Evil: 1".getBytes(StandardCharsets.UTF_8)) + "?=";
            assertThat(stub.lastRequest().header("Title")).isEqualTo(expected);
            assertThat(stub.lastRequest().header("X-Evil")).isNull();
        }
    }

    @Test
    void tokenInMessageIsRedacted() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 200, "{}");
            holder(stub.baseUrl(), "wisp-mike").activities()
                    .notify("mike", "leak " + GH_TOKEN, "token " + GH_TOKEN + " end", null);
            var r = stub.lastRequest();
            assertThat(r.body()).isEqualTo("token *** end").doesNotContain(GH_TOKEN);
            assertThat(r.header("Title")).isEqualTo("leak ***");
        }
    }

    @Test
    void noClickHeaderWhenBlank() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 200, "{}");
            holder(stub.baseUrl(), "wisp-mike").activities().notify("mike", "t", "m", "  ");
            assertThat(stub.lastRequest().header("Click")).isNull();
        }
    }

    @Test
    void blankTopicSendsNothing() throws Exception {
        try (var stub = new StubHttpServer()) {
            var h = holder(stub.baseUrl(), " ");
            h.activities().notify("mike", "t", "m", null);
            h.activities().notify("nobody", "t", "m", null);
            assertThat(stub.requests()).isEmpty();
        }
    }

    @Test
    void unreachableServerIsSwallowed() throws Exception {
        int port;
        try (var s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        var h = holder("http://127.0.0.1:" + port, "wisp-mike");
        assertThatCode(() -> h.activities().notify("mike", "t", "m", null)).doesNotThrowAnyException();
    }
}
