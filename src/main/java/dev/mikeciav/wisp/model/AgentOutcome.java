package dev.mikeciav.wisp.model;

import java.time.Instant;

public record AgentOutcome(
        AgentStatus status,
        String summary,
        String prTitle,
        String commitMessage,
        String handback,
        String sessionId,
        Instant resumeAt,
        String streamLogPath) {}
