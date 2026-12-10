package dev.mikeciav.wisp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.mikeciav.wisp.model.WorkStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class StartupGuardTest {

    @TempDir
    Path dir;

    private Path file(String name) throws Exception {
        return Files.writeString(dir.resolve(name), "secret\n");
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
    void acceptsValidConfig() throws Exception {
        Path f = file("f");
        var p = props(Map.of("a", account(f, f, "o/r"), "b", account(f, f, "o/s")));
        assertThatCode(() -> StartupGuard.check(Map.of("PATH", "/bin"), p)).doesNotThrowAnyException();
    }

    @Test
    void bindsKebabStatusKeysAndDefaults() {
        var source = new MapConfigurationPropertySource(Map.of(
                "p.owner", "mikeciav",
                "p.number", "1",
                "p.statuses.ready", "Go",
                "p.statuses.in-progress", "Busy",
                "p.statuses.in-review", "Review",
                "p.statuses.needs-human", "Help",
                "p.statuses.done", "Fin"));
        ProjectProperties p = new Binder(source).bind("p", Bindable.of(ProjectProperties.class)).get();
        assertThat(p.statusField()).isEqualTo("Status");
        assertThat(p.nameFor(WorkStatus.READY)).isEqualTo("Go");
        assertThat(p.nameFor(WorkStatus.IN_PROGRESS)).isEqualTo("Busy");
        assertThat(p.nameFor(WorkStatus.IN_REVIEW)).isEqualTo("Review");
        assertThat(p.nameFor(WorkStatus.NEEDS_HUMAN)).isEqualTo("Help");
        assertThat(p.nameFor(WorkStatus.DONE)).isEqualTo("Fin");
    }

    @Test
    void wispPropertiesDefaults() {
        WispProperties w = new Binder(new MapConfigurationPropertySource(Map.of()))
                .bindOrCreate("wisp", Bindable.of(WispProperties.class));
        assertThat(w.pollInterval().toMinutes()).isEqualTo(2);
        assertThat(w.agent().maxConcurrent()).isEqualTo(2);
        assertThat(w.agent().runTimeout().toMinutes()).isEqualTo(90);
        assertThat(w.agent().usagePauseAt()).isEqualTo(0.90);
        assertThat(w.agent().autoResume()).isTrue();
        assertThat(w.agent().sandbox()).isEqualTo("setpriv");
        assertThat(w.retries().maxHandbacks()).isEqualTo(3);
        assertThat(w.ntfy().baseUrl()).isEqualTo("http://ntfy");
        assertThat(w.paths().agentHomes()).isEqualTo(Path.of("/srv/wisp/agent-homes"));
        assertThat(w.accounts()).isEmpty();
    }
}
