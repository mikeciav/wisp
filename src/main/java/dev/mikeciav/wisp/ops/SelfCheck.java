package dev.mikeciav.wisp.ops;

import dev.mikeciav.wisp.config.AccountProperties;
import dev.mikeciav.wisp.config.AccountRegistry;
import dev.mikeciav.wisp.config.ProjectProperties;
import dev.mikeciav.wisp.github.GitHubGateway;
import dev.mikeciav.wisp.github.ProjectMeta;
import dev.mikeciav.wisp.model.WorkStatus;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Deploy smoke test: once the app is up, proves each account's token reaches GitHub, its project board
 * has the configured statuses, and Temporal answers. Logs the outcome and never throws an {@link Exception}.
 * {@link Error}s (out of memory, linkage problems) are deliberately not caught, so they crash visibly.
 */
@Component
@ConditionalOnProperty(name = "wisp.self-check.enabled", havingValue = "true")
public class SelfCheck {

    private static final Logger log = LoggerFactory.getLogger(SelfCheck.class);

    private final AccountRegistry accounts;
    private final GitHubGateway github;
    private final TemporalPing temporal;
    private final Environment env;

    public SelfCheck(AccountRegistry accounts, GitHubGateway github, TemporalPing temporal, Environment env) {
        this.accounts = accounts;
        this.github = github;
        this.temporal = temporal;
        this.env = env;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void run() {
        for (String name : accounts.accountNames()) {
            checkAccount(name);
        }
        checkTemporal();
    }

    private void checkAccount(String name) {
        AccountProperties account = accounts.get(name);
        String token;
        try {
            token = accounts.githubToken(name);
        } catch (Exception e) {
            fail("github", name, e, null);
            return;
        }
        try {
            String login = github.viewerLogin(token);
            if (login == null || login.isBlank()) {
                log.warn("self-check github FAILED account={} error=blank login", name);
                return;
            }
            log.info("self-check github ok account={} login={}", name, login);
        } catch (Exception e) {
            fail("github", name, e, token);
            return;
        }
        ProjectProperties project = account.project();
        if (project == null) {
            return;
        }
        try {
            ProjectMeta meta = github.projectMeta(token, project.owner(), project.number(), project.statusField());
            List<String> options = meta.optionIdsByName().keySet().stream().sorted().toList();
            List<String> missing = new ArrayList<>();
            for (WorkStatus status : WorkStatus.values()) {
                String configured = project.nameFor(status);
                if (!meta.optionIdsByName().containsKey(configured)) {
                    missing.add(configured);
                }
            }
            log.info("self-check project ok account={} statusOptions={} missing={}", name, options, missing);
        } catch (Exception e) {
            fail("project", name, e, token);
        }
    }

    private void checkTemporal() {
        String target = env.getProperty("spring.temporal.connection.target", "unknown");
        try {
            log.info("self-check temporal ok target={} {}", target, temporal.ping());
        } catch (Exception e) {
            fail("temporal", null, e, null);
        }
    }

    private static void fail(String part, String account, Exception e, String token) {
        String message = String.valueOf(e.getMessage());
        if (token != null && !token.isEmpty()) {
            message = message.replace(token, "[redacted]");
        }
        log.warn("self-check {} FAILED{} error={}: {}", part,
                account == null ? "" : " account=" + account, e.getClass().getSimpleName(), message);
    }
}
