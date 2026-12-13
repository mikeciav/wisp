package dev.mikeciav.wisp.temporal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.mikeciav.wisp.workflow.ActivityStubs;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.temporal.api.enums.v1.ScheduleOverlapPolicy;
import io.temporal.client.schedules.Schedule;
import io.temporal.client.schedules.ScheduleActionStartWorkflow;
import io.temporal.client.schedules.ScheduleClient;
import io.temporal.client.schedules.ScheduleDescription;
import io.temporal.client.schedules.ScheduleException;
import io.temporal.client.schedules.ScheduleHandle;
import io.temporal.client.schedules.ScheduleIntervalSpec;
import io.temporal.client.schedules.ScheduleOptions;
import io.temporal.client.schedules.ScheduleSpec;
import io.temporal.client.schedules.ScheduleState;
import io.temporal.client.schedules.ScheduleUpdate;
import io.temporal.client.schedules.ScheduleUpdateInput;
import io.temporal.workflow.Functions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ScheduleBootstrapTest {

    private final ScheduleClient client = mock(ScheduleClient.class);
    private final ScheduleHandle handle = mock(ScheduleHandle.class);
    private final List<Duration> sleeps = new ArrayList<>();

    private ScheduleBootstrap bootstrap() {
        when(client.getHandle(ScheduleBootstrap.SCHEDULE_ID)).thenReturn(handle);
        return new ScheduleBootstrap(client, Duration.ofMinutes(2), sleeps::add);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createsThenUpdatesSchedule() {
        ScheduleBootstrap bootstrap = bootstrap();
        ScheduleDescription existing = mock(ScheduleDescription.class);
        ScheduleState paused = ScheduleState.newBuilder().setPaused(true).setNote("held").build();
        Schedule old = Schedule.newBuilder(bootstrap.schedule())
                .setSpec(ScheduleSpec.newBuilder()
                        .setIntervals(List.of(new ScheduleIntervalSpec(Duration.ofMinutes(5))))
                        .build())
                .setState(paused)
                .build();
        when(existing.getSchedule()).thenReturn(old);
        when(handle.describe())
                .thenThrow(new ScheduleException(new StatusRuntimeException(Status.NOT_FOUND)))
                .thenReturn(existing);

        bootstrap.runUntilDone();

        ArgumentCaptor<Schedule> created = ArgumentCaptor.forClass(Schedule.class);
        verify(client).createSchedule(eq(ScheduleBootstrap.SCHEDULE_ID), created.capture(), any(ScheduleOptions.class));
        assertPollSchedule(created.getValue());
        verify(handle, never()).update(any());

        bootstrap.runUntilDone();

        ArgumentCaptor<Functions.Func1<ScheduleUpdateInput, ScheduleUpdate>> updater =
                ArgumentCaptor.forClass(Functions.Func1.class);
        verify(handle).update(updater.capture());
        verify(client, times(1)).createSchedule(anyString(), any(), any());
        Schedule updated = updater.getValue().apply(new ScheduleUpdateInput(existing)).getSchedule();
        assertPollSchedule(updated); // interval replaced: 5m -> 2m
        assertThat(updated.getState().isPaused()).as("an existing schedule keeps its paused state").isTrue();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void unreachableTemporalIsRetriedWithCappedBackoffUntilItWorks() {
        ScheduleBootstrap bootstrap = bootstrap();
        ScheduleException unavailable = new ScheduleException(new StatusRuntimeException(Status.UNAVAILABLE));
        when(handle.describe()).thenThrow(unavailable, unavailable, unavailable, unavailable, unavailable,
                unavailable, unavailable, unavailable,
                new ScheduleException(new StatusRuntimeException(Status.NOT_FOUND)));

        bootstrap.runUntilDone();

        verify(handle, times(9)).describe();
        verify(client).createSchedule(eq(ScheduleBootstrap.SCHEDULE_ID), any(), any());
        assertThat(sleeps).containsExactly(Duration.ofSeconds(5), Duration.ofSeconds(10), Duration.ofSeconds(20),
                Duration.ofSeconds(40), Duration.ofSeconds(80), Duration.ofSeconds(160), Duration.ofMinutes(5),
                Duration.ofMinutes(5));
    }

    @Test
    void backgroundRetriesStopOnShutdown() throws Exception {
        when(client.getHandle(ScheduleBootstrap.SCHEDULE_ID)).thenReturn(handle);
        when(handle.describe()).thenThrow(new ScheduleException(new StatusRuntimeException(Status.UNAVAILABLE)));
        CountDownLatch sleeping = new CountDownLatch(1);
        ScheduleBootstrap bootstrap = new ScheduleBootstrap(client, Duration.ofMinutes(2), d -> {
            sleeping.countDown();
            Thread.sleep(d.toMillis());
        });

        bootstrap.start(); // returns at once; the attempts run on their own thread
        assertThat(sleeping.await(5, TimeUnit.SECONDS)).isTrue();
        bootstrap.stop();
        bootstrap.thread().join(5_000);

        assertThat(bootstrap.thread().isAlive()).isFalse();
        verify(client, never()).createSchedule(anyString(), any(), any());
    }

    private static void assertPollSchedule(Schedule s) {
        assertThat(s.getPolicy().getOverlap()).isEqualTo(ScheduleOverlapPolicy.SCHEDULE_OVERLAP_POLICY_SKIP);
        assertThat(s.getSpec().getIntervals()).containsExactly(new ScheduleIntervalSpec(Duration.ofMinutes(2)));
        ScheduleActionStartWorkflow action = (ScheduleActionStartWorkflow) s.getAction();
        assertThat(action.getWorkflowType()).isEqualTo("PollWorkflow");
        assertThat(action.getOptions().getWorkflowId()).isEqualTo(ScheduleBootstrap.WORKFLOW_ID_PREFIX);
        assertThat(action.getOptions().getTaskQueue()).isEqualTo(ActivityStubs.WORKFLOW_QUEUE);
    }
}
