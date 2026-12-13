package dev.mikeciav.wisp.temporal;

import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.workflow.ActivityStubs;
import dev.mikeciav.wisp.workflow.PollWorkflow;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.enums.v1.ScheduleOverlapPolicy;
import io.temporal.client.WorkflowOptions;
import io.temporal.client.schedules.Schedule;
import io.temporal.client.schedules.ScheduleActionStartWorkflow;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleException;
import io.temporal.client.schedules.ScheduleHandle;
import io.temporal.client.schedules.ScheduleIntervalSpec;
import io.temporal.client.schedules.ScheduleOptions;
import io.temporal.client.schedules.SchedulePolicy;
import io.temporal.client.schedules.ScheduleSpec;
import io.temporal.client.schedules.ScheduleUpdate;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Creates the {@code wisp-poll} schedule, or updates it to the current poll interval if it already exists.
 * Runs on a background thread once the app is ready, so it never delays startup. Failures are retried with
 * backoff (5s doubling to 5m) until the schedule is in place or the app shuts down.
 */
@Component
@ConditionalOnProperty(name = "wisp.workers.enabled", havingValue = "true", matchIfMissing = true)
public class ScheduleBootstrap {

    public static final String SCHEDULE_ID = "wisp-poll";
    public static final String WORKFLOW_ID_PREFIX = "poll";

    static final Duration FIRST_BACKOFF = Duration.ofSeconds(5);
    static final Duration MAX_BACKOFF = Duration.ofMinutes(5);

    private static final Logger log = LoggerFactory.getLogger(ScheduleBootstrap.class);

    /** Sleeps between attempts; replaced in tests. */
    interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    private final ScheduleClient schedules;
    private final Duration pollInterval;
    private final Sleeper sleeper;
    private volatile Thread thread;

    @Autowired
    public ScheduleBootstrap(ScheduleClient schedules, WispProperties props) {
        this(schedules, props.pollInterval(), d -> Thread.sleep(d.toMillis()));
    }

    ScheduleBootstrap(ScheduleClient schedules, Duration pollInterval, Sleeper sleeper) {
        this.schedules = schedules;
        this.pollInterval = pollInterval;
        this.sleeper = sleeper;
    }

    /** Runs after the other ready listeners, so the workers are already started. */
    @EventListener(ApplicationReadyEvent.class)
    @Order(Ordered.LOWEST_PRECEDENCE)
    public void start() {
        Thread t = new Thread(this::runUntilDone, "wisp-schedule-bootstrap");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    @PreDestroy
    public void stop() {
        Thread t = thread;
        if (t != null) {
            t.interrupt();
        }
    }

    /** Thread for tests. */
    Thread thread() {
        return thread;
    }

    /**
     * Tries create-or-update until it succeeds or the thread is interrupted. The first failure is logged at
     * ERROR, later ones at WARN.
     */
    void runUntilDone() {
        Duration backoff = FIRST_BACKOFF;
        for (int attempt = 1; !Thread.currentThread().isInterrupted(); attempt++) {
            try {
                ensureSchedule();
                return;
            } catch (RuntimeException e) {
                if (attempt == 1) {
                    log.error("schedule {} could not be created or updated, retrying in {}", SCHEDULE_ID, backoff, e);
                } else {
                    log.warn("schedule {} attempt {} failed, retrying in {}: {}", SCHEDULE_ID, attempt, backoff,
                            e.toString());
                }
                try {
                    sleeper.sleep(backoff);
                } catch (InterruptedException ie) {
                    return;
                }
                backoff = backoff.multipliedBy(2);
                if (backoff.compareTo(MAX_BACKOFF) > 0) {
                    backoff = MAX_BACKOFF;
                }
            }
        }
    }


    /** One create-or-update pass. Throws on any failure other than "the schedule does not exist yet". */
    void ensureSchedule() {
        ScheduleHandle handle = schedules.getHandle(SCHEDULE_ID);
        boolean exists;
        try {
            handle.describe();
            exists = true;
        } catch (ScheduleException e) {
            if (!isNotFound(e)) {
                throw e;
            }
            exists = false;
        }
        Schedule desired = schedule();
        if (exists) {
            // Keep the schedule's state (e.g. paused from the Temporal UI); replace everything else.
            handle.update(input -> new ScheduleUpdate(Schedule.newBuilder(desired)
                    .setState(input.getDescription().getSchedule().getState())
                    .build()));
            log.info("schedule {} updated every={}", SCHEDULE_ID, pollInterval);
        } else {
            schedules.createSchedule(SCHEDULE_ID, desired, ScheduleOptions.newBuilder().build());
            log.info("schedule {} created every={}", SCHEDULE_ID, pollInterval);
        }
    }

    Schedule schedule() {
        return Schedule.newBuilder()
                .setAction(ScheduleActionStartWorkflow.newBuilder()
                        .setWorkflowType(PollWorkflow.class)
                        .setOptions(WorkflowOptions.newBuilder()
                                .setWorkflowId(WORKFLOW_ID_PREFIX)
                                .setTaskQueue(ActivityStubs.WORKFLOW_QUEUE)
                                .build())
                        .build())
                .setSpec(ScheduleSpec.newBuilder()
                        .setIntervals(List.of(new ScheduleIntervalSpec(pollInterval)))
                        .build())
                .setPolicy(SchedulePolicy.newBuilder()
                        .setOverlap(ScheduleOverlapPolicy.SCHEDULE_OVERLAP_POLICY_SKIP)
                        .build())
                .build();
    }

    /** The SDK reports a missing schedule as a ScheduleException wrapping a gRPC NOT_FOUND. */
    private static boolean isNotFound(ScheduleException e) {
        return e.getCause() instanceof StatusRuntimeException s && s.getStatus().getCode() == Status.Code.NOT_FOUND;
    }
}
