package dev.reviewbot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import dev.reviewbot.config.ReviewBotProperties;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Retries retryable failures (429, 5xx, network) with exponential backoff and jitter. */
public class RetryingLlmProvider implements LlmProvider {

    private static final Logger log = LoggerFactory.getLogger(RetryingLlmProvider.class);

    private final LlmProvider delegate;
    private final ReviewBotProperties.Retry policy;
    private final Sleeper sleeper;

    public RetryingLlmProvider(LlmProvider delegate, ReviewBotProperties.Retry policy, Sleeper sleeper) {
        this.delegate = delegate;
        this.policy = policy;
        this.sleeper = sleeper;
    }

    @Override
    public String name() {
        return delegate.name();
    }

    @Override
    public JsonNode completeJson(String system, String user, JsonSchema schema) {
        int attempts = Math.max(1, policy.maxAttempts());
        for (int attempt = 1; ; attempt++) {
            try {
                return delegate.completeJson(system, user, schema);
            } catch (LlmException e) {
                if (!e.retryable() || attempt >= attempts) {
                    throw e;
                }
                Duration wait = backoff(attempt);
                log.warn("{} failed (status {}), retry {}/{} in {} ms", name(), e.status(), attempt, attempts - 1, wait.toMillis());
                try {
                    sleeper.sleep(wait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    Duration backoff(int attempt) {
        long base = policy.initialBackoff().toMillis() * (1L << Math.min(attempt - 1, 20));
        long capped = Math.min(base, policy.maxBackoff().toMillis());
        double jitter = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        return Duration.ofMillis((long) (capped * jitter));
    }
}
