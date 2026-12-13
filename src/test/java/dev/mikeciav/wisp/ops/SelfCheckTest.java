package dev.mikeciav.wisp.ops;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.mikeciav.wisp.config.AccountProperties;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.ProjectProperties;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.github.GitHubException;
import dev.mikeciav.wisp.github.GitHubGateway;
import dev.mikeciav.wisp.github.ProjectMeta;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

@ExtendWith(OutputCaptureExtension.class)
class SelfCheckTest {

    private static final String TOKEN = "ghp_supersecretvalue123";

    @TempDir
    Path dir;

    interface Behaviour {
        String viewerLogin(String token);

        ProjectMeta projectMeta(String token, String owner, int number, String field);
    }

    private static GitHubGateway gateway(Behaviour b) {
        return (GitHubGateway) Proxy.newProxyInstance(
                GitHubGateway.class.getClassLoader(), new Class<?>[] {GitHubGateway.class}, (proxy, m, args) -> {
                    return switch (m.getName()) {
                        case "viewerLogin" -> b.viewerLogin((String) args[0]);
                        case "projectMeta" -> b.projectMeta((String) args[0], (String) args[1], (Integer) args[2],
                                (String) args[3]);
                        default -> throw new UnsupportedOperationException(m.getName());
                    };
                });
    }

    private AccountRegistry registry(boolean withProjectForMike) throws Exception {
        Path gh = Files.writeString(dir.resolve("gh"), TOKEN + "\n");
        Path claude = Files.writeString(dir.resolve("claude"), "claude-token-value\n");
        Map<String, AccountProperties> accounts = new LinkedHashMap<>();
        accounts.put("mike", new AccountProperties(gh, claude, "t", List.of("mikeciav/wisp"),
                withProjectForMike ? new ProjectProperties("mikeciav", 1, null, null) : null));
        accounts.put("stacey", new AccountProperties(gh, claude, "t", List.of("org/app"), null));
        return new AccountRegistry(new WispProperties(null, accounts, null, null, null, null));
    }

    private static ProjectMeta board(String... options) {
        Map<String, String> ids = new LinkedHashMap<>();
        for (String o : options) {
            ids.put(o, "id-" + o);
        }
        return new ProjectMeta("mikeciav", 1, 99L, ids);
    }

    private SelfCheck check(AccountRegistry reg, Behaviour b, TemporalPing ping) {
        return new SelfCheck(reg, gateway(b), ping,
                new MockEnvironment().withProperty("spring.temporal.connection.target", "temporal:7233"));
    }

    private static final TemporalPing OK_PING = () -> "serverVersion=1.2.3";

    @Test
    void logsGithubOkPerAccount(CapturedOutput output) throws Exception {
        check(registry(false), new Behaviour() {
            public String viewerLogin(String token) {
                return "octo";
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                throw new AssertionError("no project configured");
            }
        }, OK_PING).run();

        assertThat(output).contains("self-check github ok account=mike login=octo")
                .contains("self-check github ok account=stacey login=octo")
                .contains("self-check temporal ok target=temporal:7233 serverVersion=1.2.3");
    }

    @Test
    void logsMissingProjectStatuses(CapturedOutput output) throws Exception {
        check(registry(true), new Behaviour() {
            public String viewerLogin(String token) {
                return "octo";
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                return board("Backlog", "In progress", "In review", "Done");
            }
        }, OK_PING).run();

        assertThat(output).contains("self-check project ok account=mike")
                .contains("missing=[Ready for Claude, Needs human]");
    }

    @Test
    void caseOnlyDifferencesAreNotMissing(CapturedOutput output) throws Exception {
        check(registry(true), new Behaviour() {
            public String viewerLogin(String token) {
                return "octo";
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                return board("Backlog", "Ready For Claude", "In Progress", "In Review", "Done", "Needs Human");
            }
        }, OK_PING).run();

        assertThat(output).contains("self-check project ok account=mike").contains("missing=[]");
    }

    @Test
    void githubFailureIsLoggedNotThrown(CapturedOutput output) throws Exception {
        check(registry(false), new Behaviour() {
            public String viewerLogin(String token) {
                throw new GitHubException(401, "bad credentials " + token);
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                return null;
            }
        }, OK_PING).run();

        assertThat(output).contains("self-check github FAILED account=mike error=GitHubException")
                .contains("self-check github FAILED account=stacey")
                .contains("self-check temporal ok")
                .doesNotContain(TOKEN);
    }

    @Test
    void temporalFailureIsLoggedNotThrown(CapturedOutput output) throws Exception {
        check(registry(false), new Behaviour() {
            public String viewerLogin(String token) {
                return "octo";
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                return null;
            }
        }, () -> {
            throw new IllegalStateException("connection refused");
        }).run();

        assertThat(output).contains("self-check temporal FAILED error=IllegalStateException: connection refused");
    }

    @Test
    void blankLoginIsAFailure(CapturedOutput output) throws Exception {
        check(registry(false), new Behaviour() {
            public String viewerLogin(String token) {
                return "";
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                return null;
            }
        }, OK_PING).run();

        assertThat(output).contains("self-check github FAILED account=mike error=blank login")
                .doesNotContain("self-check github ok");
    }

    @Test
    void projectFailureRedactsToken(CapturedOutput output) throws Exception {
        check(registry(true), new Behaviour() {
            public String viewerLogin(String token) {
                return "octo";
            }

            public ProjectMeta projectMeta(String token, String o, int n, String f) {
                throw new GitHubException(403, "forbidden for " + token);
            }
        }, OK_PING).run();

        assertThat(output).contains("self-check project FAILED account=mike error=GitHubException")
                .contains("[redacted]")
                .doesNotContain(TOKEN);
    }

    @Test
    void unreadableTokenFileIsLoggedNotThrown(CapturedOutput output) throws Exception {
        Path missing = dir.resolve("does-not-exist");
        Map<String, AccountProperties> accounts = new LinkedHashMap<>();
        accounts.put("mike", new AccountProperties(missing, missing, "t", List.of("mikeciav/wisp"), null));
        AccountRegistry reg = new AccountRegistry(new WispProperties(null, accounts, null, null, null, null));

        check(reg, new Behaviour() {
            public String viewerLogin(String token) {
                throw new AssertionError("no token, so no GitHub call");
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                throw new AssertionError("no token, so no GitHub call");
            }
        }, OK_PING).run();

        assertThat(output).contains("self-check github FAILED account=mike error=UncheckedIOException")
                .contains("self-check temporal ok");
    }

    @Test
    void errorsPropagate() throws Exception {
        SelfCheck selfCheck = check(registry(false), new Behaviour() {
            public String viewerLogin(String token) {
                throw new OutOfMemoryError("simulated");
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                return null;
            }
        }, OK_PING);

        assertThatThrownBy(selfCheck::run).isInstanceOf(OutOfMemoryError.class);
    }

    @Test
    void checkedExceptionsAreLoggedNotThrown(CapturedOutput output) throws Exception {
        check(registry(false), new Behaviour() {
            public String viewerLogin(String token) {
                return "octo";
            }

            public ProjectMeta projectMeta(String t, String o, int n, String f) {
                return null;
            }
        }, () -> sneakyThrow(new java.io.IOException("socket closed"))).run();

        assertThat(output).contains("self-check temporal FAILED error=IOException: socket closed");
    }

    @SuppressWarnings("unchecked")
    private static <T extends Throwable, R> R sneakyThrow(Throwable t) throws T {
        throw (T) t;
    }

    @Test
    void disabledByDefault() throws Exception {
        AccountRegistry reg = registry(false);
        ApplicationContextRunner runner = new ApplicationContextRunner()
                .withUserConfiguration(SelfCheck.class)
                .withBean(AccountRegistry.class, () -> reg)
                .withBean(GitHubGateway.class, () -> gateway(null))
                .withBean(TemporalPing.class, () -> OK_PING);

        runner.run(ctx -> assertThat(ctx).doesNotHaveBean(SelfCheck.class));
        runner.withPropertyValues("wisp.self-check.enabled=true")
                .run(ctx -> assertThat(ctx).hasSingleBean(SelfCheck.class));
    }
}
