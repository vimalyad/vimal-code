package dev.vimalcode.domain;

public record GatewayKeyUsage(String gatewayKeyId, long requests, long inputTokens, long outputTokens) {}
