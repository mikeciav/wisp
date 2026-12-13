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
import io.temporal.client.schedules.ScheduleState;
import io.temporal.client.schedules.ScheduleUpdate;
import io.temporal.client.schedules.ScheduleUpdateInput;
import io.temporal.workflow.Functions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ScheduleBootstrapTest {

    private final ScheduleClient client = mock(ScheduleClient.class);
    private final ScheduleHandle handle = mock(ScheduleHandle.class);
    private final List<Duration> sleeps = new ArrayList<>();

    private ScheduleBootstrap bootstrap() {
        when(client.getHandle(ScheduleBootstrap.SCHEDULE_ID)).thenReturn(handle);
        return new ScheduleBootstrap(client, Duration.ofMinutes(2), 3, Duration.ofSeconds(1), sleeps::add);
    }

    @Test
    @SuppressWarnings("unchecked")
    void createsThenUpdatesSchedule() {
        ScheduleBootstrap bootstrap = bootstrap();
        ScheduleDescription existing = mock(ScheduleDescription.class);
        ScheduleState paused = ScheduleState.newBuilder().setPaused(true).setNote("held").build();
        when(existing.getSchedule()).thenReturn(Schedule.newBuilder(bootstrap.schedule()).setState(paused).build());
        when(handle.describe())
                .thenThrow(new ScheduleException(new StatusRuntimeException(Status.NOT_FOUND)))
                .thenReturn(existing);

        bootstrap.run(null);

        ArgumentCaptor<Schedule> created = ArgumentCaptor.forClass(Schedule.class);
        verify(client).createSchedule(eq(ScheduleBootstrap.SCHEDULE_ID), created.capture(), any(ScheduleOptions.class));
        assertPollSchedule(created.getValue());
        verify(handle, never()).update(any());

        bootstrap.run(null);

        ArgumentCaptor<Functions.Func1<ScheduleUpdateInput, ScheduleUpdate>> updater =
                ArgumentCaptor.forClass(Functions.Func1.class);
        verify(handle).update(updater.capture());
        verify(client, times(1)).createSchedule(anyString(), any(), any());
        Schedule updated = updater.getValue().apply(new ScheduleUpdateInput(existing)).getSchedule();
        assertPollSchedule(updated);
        assertThat(updated.getState().isPaused()).as("an existing schedule keeps its paused state").isTrue();
        assertThat(sleeps).isEmpty();
    }

    @Test
    void unreachableTemporalIsRetriedThenLoggedNotThrown() {
        ScheduleBootstrap bootstrap = bootstrap();
        when(handle.describe()).thenThrow(new ScheduleException(new StatusRuntimeException(Status.UNAVAILABLE)));

        bootstrap.run(null);

        verify(handle, times(3)).describe();
        verify(client, never()).createSchedule(anyString(), any(), any());
        assertThat(sleeps).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));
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
