package dev.reviewbot.llm;

import dev.reviewbot.config.ReviewBotProperties;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Named providers from {@code reviewbot.providers}, created lazily (so unused providers need no API key) and wrapped
 * with retries and, when {@code max-concurrent} is set, a limit on calls in flight.
 */
public class ProviderRegistry {

    private final Map<String, ReviewBotProperties.Provider> configs;
    private final LlmProviderFactory factory;
    private final ReviewBotProperties.Retry retry;
    private final Sleeper sleeper;
    private final Map<String, LlmProvider> cache = new ConcurrentHashMap<>();

    public ProviderRegistry(ReviewBotProperties properties, LlmProviderFactory factory, Sleeper sleeper) {
        this.configs = properties.providers();
        this.factory = factory;
        this.retry = properties.retry();
        this.sleeper = sleeper;
    }

    public LlmProvider get(String name) {
        return cache.computeIfAbsent(name, n -> {
            ReviewBotProperties.Provider config = configs.get(n);
            if (config == null) {
                throw new IllegalStateException("Unknown provider '" + n + "'; configured: " + configs.keySet());
            }
            LlmProvider limited = ConcurrencyLimitedLlmProvider.limit(factory.create(n, config), config.maxConcurrent());
            return new RetryingLlmProvider(limited, retry, sleeper);
        });
    }

    public List<LlmProvider> getAll(List<String> names) {
        return names.stream().map(this::get).toList();
    }

    public boolean isConfigured(String name) {
        return configs.containsKey(name);
    }
}
