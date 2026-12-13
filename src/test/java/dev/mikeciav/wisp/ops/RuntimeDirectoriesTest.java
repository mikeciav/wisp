package dev.mikeciav.wisp.ops;

import static org.assertj.core.api.Assertions.assertThat;

import dev.mikeciav.wisp.config.AccountProperties;
import dev.mikeciav.wisp.config.WispProperties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeDirectoriesTest {

    @TempDir
    Path tmp;

    private WispProperties props(String sandbox) {
        Map<String, AccountProperties> accounts = new LinkedHashMap<>();
        accounts.put("mike", new AccountProperties(null, null, null, List.of(), null));
        accounts.put("ana", new AccountProperties(null, null, null, List.of(), null));
        Path root = tmp.resolve("srv/wisp");
        return new WispProperties(null, accounts,
                new WispProperties.Agent(2, null, null, 0.9, true, sandbox, "claude"), null, null,
                new WispProperties.Paths(root.resolve("repos"), root.resolve("work"), root.resolve("agent-homes")));
    }

    private static String perms(Path p) throws Exception {
        return PosixFilePermissions.toString(Files.getPosixFilePermissions(p));
    }

    @Test
    void createsEveryDirectoryWithNoSandbox() throws Exception {
        List<Path> givenToAgent = new ArrayList<>();
        RuntimeDirectories dirs = new RuntimeDirectories(props("none"), givenToAgent::add);

        dirs.ensure();
        dirs.ensure(); // idempotent

        Path root = tmp.resolve("srv/wisp");
        assertThat(perms(root.resolve("repos"))).isEqualTo("rwxr-xr-x");
        assertThat(perms(root.resolve("work"))).isEqualTo("rwxr-xr-x");
        assertThat(perms(root.resolve("runs"))).isEqualTo("rwx--x--x");
        assertThat(root.resolve("agent-homes/mike")).isDirectory();
        assertThat(root.resolve("agent-homes/ana")).isDirectory();
        assertThat(givenToAgent).isEmpty();
    }

    @Test
    void agentHomesGoToTheAgentUnderSetpriv() throws Exception {
        List<Path> givenToAgent = new ArrayList<>();
        RuntimeDirectories dirs = new RuntimeDirectories(props("setpriv"), givenToAgent::add);

        dirs.ensure();

        Path homes = tmp.resolve("srv/wisp/agent-homes");
        assertThat(givenToAgent).containsExactly(homes.resolve("mike"), homes.resolve("ana"));
        assertThat(perms(homes.resolve("mike"))).isEqualTo("rwx------");
        assertThat(perms(homes.resolve("ana"))).isEqualTo("rwx------");
        assertThat(perms(homes)).isEqualTo("rwxr-xr-x");
    }
}
