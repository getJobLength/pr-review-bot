package dev.reviewbot.llm;

/**
 * Tokens used by one model call. {@code provider} is the configured name, {@code model} the model id sent.
 *
 * @param inputTokens      all input tokens, including the cached ones below
 * @param cacheWriteTokens input tokens written to the prompt cache (billed above the normal input price)
 * @param cacheReadTokens  input tokens read from the prompt cache (billed well below it)
 */
public record TokenUsage(String provider, String model, long inputTokens, long outputTokens, long cacheWriteTokens,
        long cacheReadTokens) {

    public TokenUsage(String provider, String model, long inputTokens, long outputTokens) {
        this(provider, model, inputTokens, outputTokens, 0, 0);
    }
}
