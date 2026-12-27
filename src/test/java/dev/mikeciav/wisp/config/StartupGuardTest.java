package dev.mikeciav.wisp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StartupGuardTest {

    @TempDir
    Path dir;

    private Path file(String name) throws Exception {
        Path p = Files.writeString(dir.resolve(name), "secret-token-value\n");
        Files.setPosixFilePermissions(p, PosixFilePermissions.fromString("rw-------"));
        return p;
    }

    private WispProperties props(Map<String, AccountProperties> accounts) {
        return new WispProperties(null, accounts, null, null, null, null);
    }

    private AccountProperties account(Path gh, Path claude, String... repos) {
        return new AccountProperties(gh, claude, "t", List.of(repos), null);
    }

    @Test
    void refusesAnthropicApiKey() {
        assertThatThrownBy(() -> StartupGuard.check(Map.of("ANTHROPIC_API_KEY", "x"), props(Map.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ANTHROPIC_API_KEY");
    }

    @Test
    void refusesRepoInTwoAccounts() throws Exception {
        Path f = file("f");
        var p = props(Map.of("a", account(f, f, "o/r"), "b", account(f, f, "o/r")));
        assertThatThrownBy(() -> StartupGuard.check(Map.of(), p))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("o/r");
    }

    @Test
    void refusesMissingTokenFile() throws Exception {
        var p = props(Map.of("mike", account(file("f"), dir.resolve("nope"), "o/r")));
        assertThatThrownBy(() -> StartupGuard.check(Map.of(), p))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mike");
    }

    @Test
    void refusesRepoInTwoAccountsDifferingOnlyByCase() throws Exception {
        Path f = file("f");
        var p = props(Map.of("a", account(f, f, "Mike/wisp"), "b", account(f, f, "mike/wisp")));
        assertThatThrownBy(() -> StartupGuard.check(Map.of(), p))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mike/wisp");
    }

    @Test
    void refusesTooShortTokenWithoutRevealingIt() throws Exception {
        Path ok = file("ok");
        Path shortFile = Files.writeString(dir.resolve("short"), "abc123\n");
        Files.setPosixFilePermissions(shortFile, PosixFilePermissions.fromString("rw-------"));
        var p = props(Map.of("mike", account(ok, shortFile, "o/r")));
        assertThatThrownBy(() -> StartupGuard.check(Map.of(), p))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mike")
                .hasMessageContaining("claude-token-file")
                .hasMessageNotContaining("abc123");
    }

    @Test
    void refusesBlankProjectOwner() throws Exception {
        Path f = file("f");
        var acct = new AccountProperties(f, f, "t", List.of("o/r"), new ProjectProperties(" ", 1, null, null));
        assertThatThrownBy(() -> StartupGuard.check(Map.of(), props(Map.of("mike", acct))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mike")
                .hasMessageContaining("owner");
    }

    @Test
    void refusesNonPositiveProjectNumber() throws Exception {
        Path f = file("f");
        var acct = new AccountProperties(f, f, "t", List.of("o/r"), new ProjectProperties("me", 0, null, null));
        assertThatThrownBy(() -> StartupGuard.check(Map.of(), props(Map.of("mike", acct))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mike")
                .hasMessageContaining("number");
    }

    @Test
    void refusesGroupOrWorldReadableTokenUnderSetpriv() throws Exception {
        Path ok = file("ok");
        Path loose = Files.writeString(dir.resolve("loose"), "secret-token-value\n");
        Files.setPosixFilePermissions(loose, PosixFilePermissions.fromString("rw-r-----"));
        var p = props(Map.of("mike", account(ok, loose, "o/r")));
        assertThatThrownBy(() -> StartupGuard.check(Map.of(), p))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("mike")
                .hasMessageContaining("chmod 600");
    }

    @Test
    void allowsGroupReadableTokenWhenSandboxIsNone() throws Exception {
        Path loose = Files.writeString(dir.resolve("loose"), "secret-token-value\n");
        Files.setPosixFilePermissions(loose, PosixFilePermissions.fromString("rw-r--r--"));
        var p = new WispProperties(null, Map.of("mike", account(loose, loose, "o/r")),
                new WispProperties.Agent(2, null, null, 0.9, true, "none", "claude"), null, null, null);
        assertThatCode(() -> StartupGuard.check(Map.of(), p)).doesNotThrowAnyException();
    }

    @Test
    void acceptsValidConfig() throws Exception {
        Path f = file("f");
        var p = props(Map.of("a", account(f, f, "o/r"), "b", account(f, f, "o/s")));
        assertThatCode(() -> StartupGuard.check(Map.of("PATH", "/bin"), p)).doesNotThrowAnyException();
    }
}
