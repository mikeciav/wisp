package dev.mikeciav.wisp.ops;

import dev.mikeciav.wisp.config.WispProperties;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.GroupPrincipal;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.nio.file.attribute.UserPrincipalLookupService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Creates the directories the workers write to before they start: the bare repos and worktrees (0755, owned
 * by Wisp, so the agent can read but not write them), the agent run directories (0711, as the agent runner
 * creates them) and one home per account. Under the setpriv sandbox each home belongs to {@code agent:agent}
 * with mode 0700.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(name = "wisp.workers.enabled", havingValue = "true", matchIfMissing = true)
public class RuntimeDirectories implements ApplicationRunner {

    static final String AGENT = "agent";

    private static final Logger log = LoggerFactory.getLogger(RuntimeDirectories.class);

    /** Gives a directory to the agent user; replaced in tests. */
    interface OwnerSetter {
        void giveToAgent(Path dir) throws IOException;
    }

    private final WispProperties props;
    private final OwnerSetter owner;

    @Autowired
    public RuntimeDirectories(WispProperties props) {
        this(props, RuntimeDirectories::chownToAgent);
    }

    RuntimeDirectories(WispProperties props, OwnerSetter owner) {
        this.props = props;
        this.owner = owner;
    }

    @Override
    public void run(ApplicationArguments args) {
        ensure();
    }

    void ensure() {
        WispProperties.Paths paths = props.paths();
        try {
            ensureDir(paths.repos(), "rwxr-xr-x");
            ensureDir(paths.work(), "rwxr-xr-x");
            ensureDir(runsDir(), "rwx--x--x");
            ensureDir(paths.agentHomes(), "rwxr-xr-x");
            boolean setpriv = "setpriv".equals(props.agent().sandbox());
            for (String account : props.accounts().keySet()) {
                Path home = paths.agentHomes().resolve(account);
                Files.createDirectories(home);
                if (setpriv) {
                    owner.giveToAgent(home);
                    Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwx------"));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not prepare Wisp's runtime directories", e);
        }
        log.info("runtime directories ready repos={} work={} agentHomes={}", paths.repos(), paths.work(),
                paths.agentHomes());
    }

    /** The agent runner's run directories sit next to the work directory. */
    Path runsDir() {
        return props.paths().work().toAbsolutePath().normalize().resolveSibling("runs");
    }

    private static void ensureDir(Path dir, String perms) throws IOException {
        Files.createDirectories(dir);
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString(perms));
    }

    private static void chownToAgent(Path dir) throws IOException {
        UserPrincipalLookupService lookup = dir.getFileSystem().getUserPrincipalLookupService();
        UserPrincipal user = lookup.lookupPrincipalByName(AGENT);
        GroupPrincipal group = lookup.lookupPrincipalByGroupName(AGENT);
        PosixFileAttributeView view = Files.getFileAttributeView(dir, PosixFileAttributeView.class);
        view.setOwner(user);
        view.setGroup(group);
    }
}
