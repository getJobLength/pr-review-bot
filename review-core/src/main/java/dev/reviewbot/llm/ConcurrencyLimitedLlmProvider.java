package dev.reviewbot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.concurrent.Semaphore;

/**
 * Lets at most {@code maxConcurrent} calls run at once against one provider; the rest wait their turn. It sits inside
 * the retry wrapper, so a call that is waiting to retry does not hold a slot.
 *
 * <p>Useful on accounts with low rate limits: a large pull request is split into many batches that would otherwise all
 * start together and run into HTTP 429.
 */
public final class ConcurrencyLimitedLlmProvider implements LlmProvider {

    private final LlmProvider delegate;
    private final Semaphore slots;

    public ConcurrencyLimitedLlmProvider(LlmProvider delegate, int maxConcurrent) {
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("maxConcurrent must be at least 1");
        }
        this.delegate = delegate;
        this.slots = new Semaphore(maxConcurrent, true);
    }

    /** Wraps {@code provider} when {@code maxConcurrent} is positive; 0 or less means no limit. */
    public static LlmProvider limit(LlmProvider provider, int maxConcurrent) {
        return maxConcurrent > 0 ? new ConcurrencyLimitedLlmProvider(provider, maxConcurrent) : provider;
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public JsonNode completeJson(String system, String user, JsonSchema schema) {
        try {
            slots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(delegate.name(), "interrupted while waiting for a free model call slot");
        }
        try {
            return delegate.completeJson(system, user, schema);
        } finally {
            slots.release();
        }
    }
}
