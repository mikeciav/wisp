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

    /**
     * Runs the project's setup command ({@code sh -c}) in the worktree through the sandbox, with the agent
     * environment minus WISP_RESULT. A non-zero exit or a timeout throws a non-retryable {@code SetupFailed}
     * carrying the redacted output tail.
     */
    void runSetup(String account, String workspacePath, String command);

    /**
     * Asks Claude to summarize the session for a human. On any failure, returns a fallback built from the stream
     * log (files touched, last assistant messages). Never throws; the text is redacted of known secrets.
     */
    String summarizeProgress(String account, String workspacePath, String sessionId, String streamLogPath);

    /** Best-effort removal of a paused run's directory when no summary is requested (e.g. pause cap reached). */
    void cleanupRunLog(String streamLogPath);
}
