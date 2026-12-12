package dev.mikeciav.wisp.agent;

import dev.mikeciav.wisp.model.AgentOutcome;
import dev.mikeciav.wisp.model.AgentRequest;
import io.temporal.activity.ActivityInterface;

@ActivityInterface
public interface AgentActivities {

    /**
     * Runs Claude on the workspace. PAUSED when usage crossed the pause threshold mid-run; otherwise DONE or
     * BLOCKED from the result file. Throws a retryable {@code AgentRunFailed} when the run produced no usable result.
     */
    AgentOutcome runAgent(AgentRequest req);
}
