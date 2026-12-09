package dev.reviewbot.review;

import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.llm.TokenUsage;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Tokens and cost of one review run.
 *
 * @param cost      total USD for the priced models; {@code null} when no model had a price
 * @param unpriced  models without an entry in {@code reviewbot.cost.prices}
 * @param route     why these models reviewed the pull request (empty when routing is off)
 */
public record CostReport(List<TokenUsage> usage, Double cost, Set<String> unpriced, String route) {

    public static final CostReport EMPTY = new CostReport(List.of(), null, Set.of(), "");

    public CostReport {
        usage = usage == null ? List.of() : List.copyOf(usage);
        unpriced = unpriced == null ? Set.of() : Set.copyOf(unpriced);
        route = route == null ? "" : route;
    }

    public static CostReport of(List<TokenUsage> usage, ReviewBotProperties.Cost prices, String route) {
        double total = 0;
        boolean anyPriced = false;
        Set<String> unpriced = new LinkedHashSet<>();
        for (TokenUsage u : usage) {
            ReviewBotProperties.Price price = prices.priceOf(u.model()).orElse(null);
            if (price == null) {
                unpriced.add(u.model());
                continue;
            }
            anyPriced = true;
            total += price.cost(u.inputTokens(), u.outputTokens(), u.cacheWriteTokens(), u.cacheReadTokens());
        }
        return new CostReport(usage, anyPriced ? total : null, unpriced, route);
    }

    public long inputTokens() {
        return usage.stream().mapToLong(TokenUsage::inputTokens).sum();
    }

    public long cacheReadTokens() {
        return usage.stream().mapToLong(TokenUsage::cacheReadTokens).sum();
    }

    public long outputTokens() {
        return usage.stream().mapToLong(TokenUsage::outputTokens).sum();
    }

    /** For example "$0.0421 (12,345 input + 2,345 output tokens; claude-opus-5-5 ×3, claude-haiku-5-5)". */
    public String describe() {
        if (usage.isEmpty()) {
            return "";
        }
        Map<String, Integer> calls = new LinkedHashMap<>();
        usage.forEach(u -> calls.merge(u.model(), 1, Integer::sum));
        StringBuilder models = new StringBuilder();
        calls.forEach((m, n) -> models.append(models.isEmpty() ? "" : ", ").append(m).append(n > 1 ? " ×" + n : ""));
        String cached = cacheReadTokens() > 0 ? String.format(Locale.ROOT, " (%,d from cache)", cacheReadTokens()) : "";
        String tokens = String.format(Locale.ROOT, "%,d input%s + %,d output tokens; %s", inputTokens(), cached,
                outputTokens(), models);
        String price = cost == null ? "unknown" : String.format(Locale.ROOT, "$%.4f", cost);
        String missing = unpriced.isEmpty() || cost == null ? "" : "; no price for " + String.join(", ", unpriced);
        return price + " (" + tokens + missing + ")";
    }
}
