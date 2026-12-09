package dev.reviewbot.llm;

/** Tokens used by one model call. {@code provider} is the configured name, {@code model} the model id sent. */
public record TokenUsage(String provider, String model, long inputTokens, long outputTokens) {}
