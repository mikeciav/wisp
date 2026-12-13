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
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Creates the {@code wisp-poll} schedule, or updates it to the current poll interval if it already exists.
 * A Temporal server that is briefly unreachable at startup is retried with backoff; if it stays unreachable
 * the failure is logged and the app keeps running, and the next restart tries again.
 */
@Component
@ConditionalOnProperty(name = "wisp.workers.enabled", havingValue = "true", matchIfMissing = true)
public class ScheduleBootstrap implements ApplicationRunner {

    public static final String SCHEDULE_ID = "wisp-poll";
    public static final String WORKFLOW_ID_PREFIX = "poll";

    static final int DEFAULT_ATTEMPTS = 5;
    static final Duration DEFAULT_FIRST_BACKOFF = Duration.ofSeconds(2);

    private static final Logger log = LoggerFactory.getLogger(ScheduleBootstrap.class);

    /** Sleeps between attempts; replaced in tests. */
    interface Sleeper {
        void sleep(Duration d) throws InterruptedException;
    }

    private final ScheduleClient schedules;
    private final Duration pollInterval;
    private final int attempts;
    private final Duration firstBackoff;
    private final Sleeper sleeper;

    @Autowired
    public ScheduleBootstrap(ScheduleClient schedules, WispProperties props) {
        this(schedules, props.pollInterval(), DEFAULT_ATTEMPTS, DEFAULT_FIRST_BACKOFF,
                d -> Thread.sleep(d.toMillis()));
    }

    ScheduleBootstrap(ScheduleClient schedules, Duration pollInterval, int attempts, Duration firstBackoff,
            Sleeper sleeper) {
        this.schedules = schedules;
        this.pollInterval = pollInterval;
        this.attempts = attempts;
        this.firstBackoff = firstBackoff;
        this.sleeper = sleeper;
    }

    @Override
    public void run(ApplicationArguments args) {
        Duration backoff = firstBackoff;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                ensureSchedule();
                return;
            } catch (RuntimeException e) {
                if (attempt == attempts) {
                    log.error("schedule {} could not be created or updated after {} attempts; polling will not run"
                            + " until the next restart", SCHEDULE_ID, attempts, e);
                    return;
                }
                log.warn("schedule {} attempt {}/{} failed, retrying in {}: {}", SCHEDULE_ID, attempt, attempts,
                        backoff, e.toString());
                try {
                    sleeper.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    log.error("schedule {} bootstrap interrupted", SCHEDULE_ID);
                    return;
                }
                backoff = backoff.multipliedBy(2);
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
