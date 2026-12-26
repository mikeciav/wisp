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

    private NotifyActivities activities(String baseUrl, String topic) throws Exception {
        Path gh = Files.writeString(dir.resolve("gh"), GH_TOKEN + "\n");
        Path claude = Files.writeString(dir.resolve("claude"), "sk-ant-claudesecret456\n");
        var accounts = Map.of("mike", new AccountProperties(gh, claude, topic, List.of("o/r"), null));
        var ntfy = baseUrl == null ? null : new WispProperties.Ntfy(baseUrl);
        var props = new WispProperties(null, accounts, null, null, ntfy, null);
        return new NotifyActivitiesImpl(new NtfyClient(props, new AccountRegistry(props)));
    }

    @Test
    void postsToAccountTopicWithHeaders() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 200, "{}");
            activities(stub.baseUrl() + "/", "wisp-mike")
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
            var a = activities(stub.baseUrl(), "wisp-mike");
            assertThatCode(() -> a.notify("mike", "t", "m", null)).doesNotThrowAnyException();
            assertThat(stub.requests()).hasSize(1);
        }
    }

    @Test
    void nonAsciiTitleAndClickAreEncoded() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 200, "{}");
            activities(stub.baseUrl(), "wisp-mike")
                    .notify("mike", "Café\r\n\u0085X-Evil: 1", "m", "https://example.test/café/日本語");
            String expectedTitle = "=?UTF-8?B?"
                    + Base64.getEncoder().encodeToString("CaféX-Evil: 1".getBytes(StandardCharsets.UTF_8)) + "?=";
            String expectedClick = "=?UTF-8?B?"
                    + Base64.getEncoder().encodeToString("https://example.test/café/日本語".getBytes(StandardCharsets.UTF_8))
                    + "?=";
            assertThat(stub.lastRequest().header("Title")).isEqualTo(expectedTitle);
            assertThat(stub.lastRequest().header("Click")).isEqualTo(expectedClick);
            assertThat(stub.lastRequest().header("X-Evil")).isNull();
        }
    }

    @Test
    void tokenInMessageIsRedacted() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 200, "{}");
            activities(stub.baseUrl(), "wisp-mike")
                    .notify("mike", "leak " + GH_TOKEN, "token " + GH_TOKEN + " end",
                            "https://example.test/" + GH_TOKEN);
            var r = stub.lastRequest();
            assertThat(r.body()).isEqualTo("token *** end").doesNotContain(GH_TOKEN);
            assertThat(r.header("Title")).isEqualTo("leak ***");
            assertThat(r.header("Click")).isEqualTo("https://example.test/***").doesNotContain(GH_TOKEN);
        }
    }

    @Test
    void noClickOrTitleHeaderWhenBlank() throws Exception {
        try (var stub = new StubHttpServer()) {
            stub.queue("POST", "/wisp-mike", 200, "{}");
            activities(stub.baseUrl(), "wisp-mike").notify("mike", "\u0007", "m", "  ");
            assertThat(stub.lastRequest().header("Title")).isNull();
            assertThat(stub.lastRequest().header("Click")).isNull();
        }
    }

    @Test
    void blankOrInvalidTopicOrBaseUrlSendsNothing() throws Exception {
        try (var stub = new StubHttpServer()) {
            activities(stub.baseUrl(), " ").notify("mike", "t", "m", null);
            activities(stub.baseUrl(), "..").notify("mike", "t", "m", null);
            activities(stub.baseUrl(), "a/b").notify("mike", "t", "m", null);
            activities(stub.baseUrl(), "wisp-mike").notify("nobody", "t", "m", null);
            activities("", "wisp-mike").notify("mike", "t", "m", null);
            activities(null, "wisp-mike").notify("mike", "t", "m", null);
            assertThat(stub.requests()).isEmpty();
        }
    }

    @Test
    void unreachableServerIsSwallowed() throws Exception {
        int port;
        try (var s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        var a = activities("http://127.0.0.1:" + port, "wisp-mike");
        assertThatCode(() -> a.notify("mike", "t", "m", null)).doesNotThrowAnyException();
    }
}
