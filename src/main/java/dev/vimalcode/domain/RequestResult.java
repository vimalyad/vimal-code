package dev.vimalcode.domain;

public record RequestResult(String state, int status, long durationMs, String upstreamId, Usage usage) {}
