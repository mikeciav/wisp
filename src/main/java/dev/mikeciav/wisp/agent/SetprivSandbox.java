package dev.mikeciav.wisp.agent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Runs the command as the unprivileged {@code agent} user via setpriv, with no-new-privs so setuid binaries
 * can't raise it back. setsid (outermost) and setpriv both exec, so the process's pid is the command's own pid.
 */
public final class SetprivSandbox implements Sandbox {

    static final List<String> PREFIX =
            List.of("setpriv", "--reuid=agent", "--regid=agent", "--init-groups", "--no-new-privs", "--");

    private final String setsid;

    /**
     * {@code setsid} is the setsid binary's path, or null to run without a session of its own. Production code
     * builds this through {@link Sandbox#forMode}, which insists on setsid.
     */
    SetprivSandbox(String setsid) {
        this.setsid = setsid;
    }

    @Override
    public ProcessBuilder wrap(List<String> command, Path workDir, Map<String, String> env) {
        List<String> full = new ArrayList<>(PREFIX);
        full.addAll(command);
        return Sandbox.isolated(setsid, full, workDir, env);
    }

    @Override
    public boolean ownProcessGroup() {
        return setsid != null;
    }
}
