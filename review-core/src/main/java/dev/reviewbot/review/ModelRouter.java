package dev.reviewbot.review;

import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.diff.PathFilter;
import java.util.List;
import java.util.Locale;

/**
 * Picks the review providers for a pull request from its size and risk ({@code reviewbot.cost.routing}), and applies
 * the per-review budget ({@code reviewbot.cost.max-per-review}).
 */
public final class ModelRouter {

    /** Rough output per review batch, used only for the budget estimate. */
    static final int ESTIMATED_OUTPUT_TOKENS_PER_BATCH = 4000;

    /**
     * @param providers providers to use, or empty for the configured {@code review.providers}
     * @param label     why, for the review details (empty when routing is off)
     * @param skip      non-null when the review must not run because of the budget
     */
    public record Route(List<String> providers, String label, String skip) {

        static Route standard() {
            return new Route(List.of(), "", null);
        }
    }

    private final ReviewBotProperties properties;

    public ModelRouter(ReviewBotProperties properties) {
        this.properties = properties;
    }

    public Route route(List<FileDiff> reviewable, int estimatedInputTokens, int batches) {
        ReviewBotProperties.Cost cost = properties.cost();
        ReviewBotProperties.Routing routing = cost.routing();
        int lines = reviewable.stream().mapToInt(f -> f.addedCount() + f.removedCount()).sum();
        Route route = Route.standard();
        if (routing.enabled()) {
            PathFilter risky = new PathFilter(routing.riskyPaths());
            String riskyPath = routing.riskyPaths().isEmpty() ? null
                    : reviewable.stream().map(FileDiff::path).filter(risky::isIgnored).findFirst().orElse(null);
            if (riskyPath != null && !routing.largeProviders().isEmpty()) {
                route = new Route(routing.largeProviders(), "risky path " + riskyPath, null);
            } else if (lines >= routing.largeMinLines() && !routing.largeProviders().isEmpty()) {
                route = new Route(routing.largeProviders(), "large change, " + lines + " lines", null);
            } else if (lines <= routing.smallMaxLines() && !routing.smallProviders().isEmpty()) {
                route = new Route(routing.smallProviders(), "small change, " + lines + " lines", null);
            } else {
                route = new Route(List.of(), "medium change, " + lines + " lines", null);
            }
        }
        Double budget = cost.maxPerReview();
        if (budget == null || budget <= 0) {
            return route;
        }
        Double estimate = estimate(providersOf(route), estimatedInputTokens, batches);
        if (estimate == null || estimate <= budget) {
            return route;
        }
        List<String> small = routing.smallProviders();
        if (!small.isEmpty() && !small.equals(providersOf(route))) {
            Double smallEstimate = estimate(small, estimatedInputTokens, batches);
            if (smallEstimate != null && smallEstimate <= budget) {
                return new Route(small, String.format(Locale.ROOT, "budget: estimated $%.2f > $%.2f, downgraded", estimate, budget),
                        null);
            }
        }
        return new Route(route.providers(), route.label(), String.format(Locale.ROOT,
                "the estimated cost $%.2f exceeds the per-review budget of $%.2f (reviewbot.cost.max-per-review)", estimate, budget));
    }

    private List<String> providersOf(Route route) {
        return route.providers().isEmpty() ? properties.review().providers() : route.providers();
    }

    /**
     * Estimated USD for one review with these providers, or null if a provider is unknown or unpriced. Following
     * {@code review.strategy}: {@code single} and {@code fallback} normally run only the first provider;
     * {@code ensemble} runs all of them plus the judge.
     */
    Double estimate(List<String> providerNames, int inputTokens, int batches) {
        List<String> running = new java.util.ArrayList<>(providerNames);
        String strategy = properties.review().strategy() == null ? "single" : properties.review().strategy().strip();
        if (!"ensemble".equalsIgnoreCase(strategy)) {
            running = running.isEmpty() ? running : List.of(running.getFirst());
        } else if (properties.review().judge() != null && !properties.review().judge().isBlank()) {
            running.add(properties.review().judge());
        }
        double total = 0;
        for (String name : running) {
            ReviewBotProperties.Provider p = properties.providers().get(name);
            if (p == null) {
                return null;
            }
            ReviewBotProperties.Price price = properties.cost().priceOf(p.model()).orElse(null);
            if (price == null) {
                return null;
            }
            // Priced per batch: each batch is its own call, so a long-context tier applies per call, not to the sum.
            int perBatch = batches <= 0 ? inputTokens : inputTokens / batches;
            total += Math.max(1, batches) * price.cost(perBatch, ESTIMATED_OUTPUT_TOKENS_PER_BATCH);
        }
        return total;
    }
}
