package dev.reviewbot.review;

import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.context.RepoGuidelines;
import dev.reviewbot.llm.FallbackLlmProvider;
import dev.reviewbot.llm.LlmProvider;
import dev.reviewbot.llm.ProviderRegistry;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;

/** Turns {@code reviewbot.review.*} and {@code reviewbot.summary.*} into executors/providers. */
public class ReviewStrategies {

    private final ReviewBotProperties properties;
    private final ProviderRegistry registry;
    private final ExecutorService executor;
    private final FindingMerger merger;

    public ReviewStrategies(ReviewBotProperties properties, ProviderRegistry registry, ExecutorService executor, FindingMerger merger) {
        this.properties = properties;
        this.registry = registry;
        this.executor = executor;
        this.merger = merger;
    }

    public ReviewExecutor reviewExecutor(RepoGuidelines guidelines) {
        return reviewExecutor(guidelines, List.of());
    }

    /** @param providers overrides {@code review.providers} when not empty (model routing) */
    public ReviewExecutor reviewExecutor(RepoGuidelines guidelines, List<String> providers) {
        ReviewBotProperties.Review review = properties.review();
        List<String> names = providers == null || providers.isEmpty()
                ? requireProviders(review.providers(), "reviewbot.review.providers") : providers;
        return switch (normalize(review.strategy())) {
            case "single" -> new ProviderReviewExecutor(registry.get(names.getFirst()));
            // A routed provider is tried first; the configured providers stay behind it as fallbacks.
            case "fallback" -> new ProviderReviewExecutor(new FallbackLlmProvider(registry.getAll(
                    java.util.stream.Stream.concat(names.stream(), review.providers().stream()).distinct().toList())));
            case "ensemble" -> new EnsembleReviewExecutor(registry.getAll(names),
                    review.judge() == null || review.judge().isBlank() ? null : registry.get(review.judge()),
                    merger, executor, guidelines);
            default -> throw new IllegalStateException("Unknown reviewbot.review.strategy '" + review.strategy()
                    + "' (expected single, fallback or ensemble)");
        };
    }

    /** Summaries use {@code single} or {@code fallback}; {@code ensemble} is treated as fallback (one summary is enough). */
    public LlmProvider summaryProvider() {
        ReviewBotProperties.Summary summary = properties.summary();
        List<String> names = requireProviders(summary.providers(), "reviewbot.summary.providers");
        return switch (normalize(summary.strategy())) {
            case "single" -> registry.get(names.getFirst());
            case "fallback", "ensemble" -> names.size() == 1 ? registry.get(names.getFirst()) : new FallbackLlmProvider(registry.getAll(names));
            default -> throw new IllegalStateException("Unknown reviewbot.summary.strategy '" + summary.strategy() + "'");
        };
    }

    /** Provider for checking whether earlier comments were fixed: {@code review.resolve-providers} or the summary ones. */
    public LlmProvider resolveProvider() {
        List<String> names = properties.review().resolveProviders();
        if (names.isEmpty()) {
            return summaryProvider();
        }
        return names.size() == 1 ? registry.get(names.getFirst()) : new FallbackLlmProvider(registry.getAll(names));
    }

    private static List<String> requireProviders(List<String> names, String key) {
        if (names == null || names.isEmpty()) {
            throw new IllegalStateException(key + " must list at least one provider");
        }
        return names;
    }

    private static String normalize(String s) {
        return s == null ? "single" : s.strip().toLowerCase(Locale.ROOT);
    }
}
