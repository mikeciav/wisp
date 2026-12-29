package dev.mikeciav.wisp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.mikeciav.wisp.model.WorkStatus;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.FileSystemResource;

class WispPropertiesTest {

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
    void partialStatusBindingKeepsOtherDefaults() {
        var source = new MapConfigurationPropertySource(Map.of(
                "p.owner", "mikeciav",
                "p.number", "1",
                "p.statuses.in-review", "Under review"));
        ProjectProperties p = new Binder(source).bind("p", Bindable.of(ProjectProperties.class)).get();
        assertThat(p.nameFor(WorkStatus.IN_REVIEW)).isEqualTo("Under review");
        assertThat(p.nameFor(WorkStatus.READY)).isEqualTo("Ready for Claude");
        assertThat(p.nameFor(WorkStatus.IN_PROGRESS)).isEqualTo("In progress");
        assertThat(p.nameFor(WorkStatus.NEEDS_HUMAN)).isEqualTo("Needs human");
        assertThat(p.nameFor(WorkStatus.DONE)).isEqualTo("Done");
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
        assertThat(w.filter().isActive()).isFalse();
        assertThat(w.filter().requiredLabel()).isEmpty();
        assertThat(w.filter().excludedLabels()).isEmpty();
    }

    @Test
    void bindsLabelFilterAndChecksCaseInsensitiveMatches() {
        var source = new MapConfigurationPropertySource(Map.of(
                "wisp.filter.required-label", " test-only ",
                "wisp.filter.excluded-labels[0]", " do-not-run ",
                "wisp.filter.excluded-labels[1]", "   "));
        WispProperties w = new Binder(source).bind("wisp", Bindable.of(WispProperties.class)).get();

        assertThat(w.filter().isActive()).isTrue();
        assertThat(w.filter().requiredLabel()).isEqualTo("test-only");
        assertThat(w.filter().excludedLabels()).containsExactly("do-not-run");
        assertThat(w.filter().matches(Set.of("Test-Only", "claude:auto"))).isTrue();
        assertThat(w.filter().matches(Set.of("claude:auto"))).isFalse();
        assertThat(w.filter().matches(Set.of("test-only", "DO-NOT-RUN"))).isFalse();
    }

    @Test
    void rejectsRequiredLabelThatOverlapsExcludedLabels() {
        assertThatThrownBy(() -> new WispProperties.Filter("test-only", List.of("other", "Test-Only")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("required-label");
    }

    @Test
    void accountsKeepConfigOrder() {
        Map<String, AccountProperties> in = new LinkedHashMap<>();
        for (String n : List.of("zed", "alpha", "mike", "bravo", "yankee")) {
            in.put(n, new AccountProperties(null, null, "t", List.of(), null));
        }
        var w = new WispProperties(null, in, null, null, null, null);
        assertThat(w.accounts().keySet()).containsExactly("zed", "alpha", "mike", "bravo", "yankee");
    }

    @Test
    void committedExampleConfigBinds() throws Exception {
        List<PropertySource<?>> sources = new YamlPropertySourceLoader()
                .load("example", new FileSystemResource("config/application-example.yml"));
        Binder binder = new Binder(ConfigurationPropertySources.from(sources));
        WispProperties w = binder.bind("wisp", Bindable.of(WispProperties.class)).get();
        assertThat(w.accounts().keySet()).containsExactly("mike", "stacey");
        AccountProperties mike = w.accounts().get("mike");
        assertThat(mike.repos()).containsExactly("mikeciav/wisp");
        assertThat(mike.project().number()).isEqualTo(1);
        assertThat(mike.project().nameFor(WorkStatus.IN_REVIEW)).isEqualTo("In review");
        assertThat(w.accounts().get("stacey").repos()).containsExactly("some-org/team-app");
        assertThat(w.accounts().get("stacey").project()).isNull();
        assertThat(w.filter().requiredLabel()).isEmpty();
        assertThat(w.filter().excludedLabels()).containsExactly("test-only");
    }
}
