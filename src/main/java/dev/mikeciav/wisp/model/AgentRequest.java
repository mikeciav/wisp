package dev.mikeciav.wisp.model;

public record AgentRequest(String account, String workspacePath, String prompt, double usagePauseAt) {}
