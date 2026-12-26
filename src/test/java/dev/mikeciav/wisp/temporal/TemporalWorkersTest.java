package dev.mikeciav.wisp.temporal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import dev.mikeciav.wisp.agent.AgentActivitiesImpl;
import dev.mikeciav.wisp.agent.UsageActivitiesImpl;
import dev.mikeciav.wisp.config.WispProperties;
import dev.mikeciav.wisp.git.GitActivitiesImpl;
import dev.mikeciav.wisp.github.GitHubActivitiesImpl;
import dev.mikeciav.wisp.notify.NotifyActivitiesImpl;
import dev.mikeciav.wisp.workflow.PollActivitiesImpl;
import io.temporal.testing.TestWorkflowEnvironment;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TemporalWorkersTest {

    @Test
    void agentQueueCappedAtConfiguredMax() {
        assertThat(TemporalWorkers.agentWorkerOptions(2).getMaxConcurrentActivityExecutionSize()).isEqualTo(2);
    }

    @Test
    void registersEveryImplementationWithoutTypeClashes() {
        WispProperties props = new WispProperties(null, Map.of(),
                new WispProperties.Agent(2, null, null, 0.9, true, "none", "claude"), null, null, null);
        try (TestWorkflowEnvironment env = TestWorkflowEnvironment.newInstance()) {
            TemporalWorkers workers = new TemporalWorkers(env.getWorkflowClient(), props,
                    mock(GitHubActivitiesImpl.class), mock(GitActivitiesImpl.class), mock(NotifyActivitiesImpl.class),
                    mock(UsageActivitiesImpl.class), mock(PollActivitiesImpl.class), mock(AgentActivitiesImpl.class));
            workers.start();
            workers.stop();
        }
    }
}
