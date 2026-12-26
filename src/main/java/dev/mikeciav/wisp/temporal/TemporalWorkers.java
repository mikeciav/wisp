package dev.mikeciav.wisp.temporal;

import dev.mikeciav.wisp.agent.AgentActivitiesImpl;
import dev.mikeciav.wisp.agent.UsageActivitiesImpl;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.git.GitActivitiesImpl;
import dev.mikeciav.wisp.github.GitHubActivitiesImpl;
import dev.mikeciav.wisp.notify.NotifyActivitiesImpl;
import dev.mikeciav.wisp.workflow.ActivityStubs;
import dev.mikeciav.wisp.workflow.IssueWorkflowImpl;
import dev.mikeciav.wisp.workflow.PollActivitiesImpl;
import dev.mikeciav.wisp.workflow.PollWorkflowImpl;
import io.temporal.client.WorkflowClient;
import io.temporal.worker.Worker;
import io.temporal.worker.WorkerFactory;
import io.temporal.worker.WorkerOptions;
import jakarta.annotation.PreDestroy;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;

/**
 * Wisp's own Temporal workers. The starter only supplies the {@link WorkflowClient} (it has no worker
 * configuration, so it creates no WorkerFactory). Two task queues: {@code wisp} runs the workflows and every
 * short activity, {@code wisp-agent} runs the long Claude activities, capped at {@code wisp.agent.max-concurrent}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "wisp.workers.enabled", havingValue = "true", matchIfMissing = true)
public class TemporalWorkers {

    private static final Logger log = LoggerFactory.getLogger(TemporalWorkers.class);

    /** How long shutdown waits for running activities before interrupting them. Fits inside fly.toml kill_timeout. */
    static final long SHUTDOWN_GRACE_SECONDS = 10;

    private final WorkerFactory factory;

    public TemporalWorkers(WorkflowClient client, WispProperties props,
            GitHubActivitiesImpl github, GitActivitiesImpl git, NotifyActivitiesImpl notify,
            UsageActivitiesImpl usage, PollActivitiesImpl poll, AgentActivitiesImpl agent) {
        factory = WorkerFactory.newInstance(client);

        Worker main = factory.newWorker(ActivityStubs.WORKFLOW_QUEUE);
        main.registerWorkflowImplementationTypes(PollWorkflowImpl.class, IssueWorkflowImpl.class);
        main.registerActivitiesImplementations(github, git, notify, usage, poll);

        Worker agentWorker = factory.newWorker(ActivityStubs.AGENT_QUEUE,
                agentWorkerOptions(props.agent().maxConcurrent()));
        agentWorker.registerActivitiesImplementations(agent);
    }

    /** Options for the {@code wisp-agent} worker: at most {@code max} agent activities run at once. */
    public static WorkerOptions agentWorkerOptions(int max) {
        return WorkerOptions.newBuilder()
                .setMaxConcurrentActivityExecutionSize(max)
                .build();
    }

    // Ahead of the schedule bootstrap, which runs last among the ready listeners.
    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE - 1)
    public void start() {
        factory.start();
        log.info("temporal workers started queues={},{}", ActivityStubs.WORKFLOW_QUEUE, ActivityStubs.AGENT_QUEUE);
    }

    @PreDestroy
    public void stop() {
        if (!factory.isStarted() || factory.isTerminated()) {
            return;
        }
        log.info("temporal workers shutting down");
        factory.shutdown();
        factory.awaitTermination(SHUTDOWN_GRACE_SECONDS, TimeUnit.SECONDS);
        if (!factory.isTerminated()) {
            factory.shutdownNow();
        }
    }
}
