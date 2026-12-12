package dev.mikeciav.wisp.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AccountRegistryTest {

    @TempDir
    Path dir;

    private static AccountProperties account(Path gh, Path claude, String... repos) {
        return new AccountProperties(gh, claude, "topic", List.of(repos), null);
    }

    private AccountRegistry registry() {
        Map<String, AccountProperties> accounts = Map.of(
                "mike", account(dir.resolve("g"), dir.resolve("c"), "mikeciav/wisp"),
                "stacey", account(dir.resolve("g"), dir.resolve("c"), "some-org/team-app"));
        return new AccountRegistry(new WispProperties(null, accounts, null, null, null, null));
    }

    @Test
    void mapsRepoToItsAccount() {
        assertThat(registry().accountFor("some-org/team-app")).isEqualTo("stacey");
        assertThat(registry().accountFor("mikeciav/wisp")).isEqualTo("mike");
    }

    @Test
    void repoLookupIsCaseInsensitive() {
        assertThat(registry().accountFor("Some-Org/Team-App")).isEqualTo("stacey");
    }

    @Test
    void configuredRepoCaseIsNormalized() {
        AccountProperties a = account(dir.resolve("g"), dir.resolve("c"), "Mike/Wisp");
        assertThat(a.repos()).containsExactly("mike/wisp");
    }

    @Test
    void unknownRepoIsRejected() {
        assertThatThrownBy(() -> registry().accountFor("x/y")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsTokensFromFilesTrimmed() throws Exception {
        Files.writeString(dir.resolve("g"), "ghp_abc\n");
        Files.writeString(dir.resolve("c"), "  sk-claude \n");
        AccountRegistry registry = registry();
        assertThat(registry.githubToken("mike")).isEqualTo("ghp_abc");
        assertThat(registry.claudeToken("mike")).isEqualTo("sk-claude");
        assertThat(registry.namedSecretValues())
                .containsEntry("mike github token", "ghp_abc")
                .containsEntry("stacey claude token", "sk-claude")
                .hasSize(4);
    }
}
