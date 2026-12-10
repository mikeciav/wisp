package dev.mikeciav.wisp.model;

public record Workspace(String path, String branch, String baseBranch, boolean continuedExistingBranch) {}
