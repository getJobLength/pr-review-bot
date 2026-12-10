package dev.reviewbot.review;

import static org.assertj.core.api.Assertions.assertThat;

import dev.reviewbot.TestSupport;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.diff.DiffParser;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.llm.TokenUsage;
import dev.reviewbot.llm.UsageLedger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;

class CostControlTest {

    private static final Map<String, String> BASE = Map.of(
            "reviewbot.providers.opus.type", "anthropic",
            "reviewbot.providers.opus.model", "claude-opus-5-5",
            "reviewbot.providers.sonnet.type", "anthropic",
            "reviewbot.providers.sonnet.model", "claude-sonnet-5-5",
            "reviewbot.review.providers", "opus",
            "reviewbot.cost.prices.[claude-opus-5-5].input", "4",
            "reviewbot.cost.prices.[claude-opus-5-5].output", "20",
            "reviewbot.cost.prices.[claude-sonnet-5-5].input", "2",
            "reviewbot.cost.prices.[claude-sonnet-5-5].output", "10");

    private static ReviewBotProperties props(Map<String, String> extra) {
        Map<String, String> all = new HashMap<>(BASE);
        all.putAll(extra);
        return TestSupport.properties(all);
    }

    private static Map<String, String> routing() {
        return Map.of("reviewbot.cost.routing.enabled", "true",
                "reviewbot.cost.routing.small-max-lines", "10",
                "reviewbot.cost.routing.small-providers", "sonnet",
                "reviewbot.cost.routing.large-min-lines", "100",
                "reviewbot.cost.routing.large-providers", "opus",
                "reviewbot.cost.routing.risky-paths", "**/security/**");
    }

    private static List<FileDiff> diffOf(String path, int lines) {
        StringBuilder d = new StringBuilder("diff --git a/" + path + " b/" + path + "\n--- a/" + path + "\n+++ b/" + path
                + "\n@@ -1,0 +1," + lines + " @@\n");
        for (int i = 0; i < lines; i++) {
            d.append("+line ").append(i).append('\n');
        }
        return DiffParser.parse(d.toString());
    }

    @Test
    void routesBySizeAndRisk() {
        ModelRouter router = new ModelRouter(props(routing()));
        assertThat(router.route(diffOf("src/A.java", 5), 1000, 1))
                .satisfies(r -> assertThat(r.providers()).containsExactly("sonnet"))
                .satisfies(r -> assertThat(r.label()).isEqualTo("small change, 5 lines"));
        assertThat(router.route(diffOf("src/A.java", 50), 1000, 1).providers()).isEmpty();
        assertThat(router.route(diffOf("src/A.java", 150), 1000, 1).label()).isEqualTo("large change, 150 lines");
        assertThat(router.route(diffOf("src/security/Tokens.java", 3), 1000, 1))
                .satisfies(r -> assertThat(r.providers()).containsExactly("opus"))
                .satisfies(r -> assertThat(r.label()).isEqualTo("risky path src/security/Tokens.java"));
        assertThat(new ModelRouter(props(Map.of())).route(diffOf("src/A.java", 5), 1000, 1))
                .isEqualTo(new ModelRouter.Route(List.of(), "", null));
    }

    @Test
    void longContextTierAppliesPerCallNotToTheWholeReview() {
        Map<String, String> extra = new HashMap<>(Map.of(
                "reviewbot.providers.haiku.type", "anthropic",
                "reviewbot.providers.haiku.model", "claude-haiku-5-5",
                "reviewbot.cost.prices.[claude-haiku-5-5].input", "0.10",
                "reviewbot.cost.prices.[claude-haiku-5-5].output", "0.50",
                "reviewbot.cost.prices.[claude-haiku-5-5].long-context-above", "100000",
                "reviewbot.cost.prices.[claude-haiku-5-5].long-input", "0.50",
                "reviewbot.cost.prices.[claude-haiku-5-5].long-output", "2.50"));
        ModelRouter router = new ModelRouter(props(extra));
        // 3 batches of 60k tokens: each call is below the threshold -> 3 * (0.006 + 0.002) = 0.024
        assertThat(router.estimate(List.of("haiku"), 180_000, 3)).isCloseTo(0.024, org.assertj.core.data.Offset.offset(1e-9));
        // 1 batch of 180k tokens: long-context prices -> 0.09 + 0.01 = 0.10
        assertThat(router.estimate(List.of("haiku"), 180_000, 1)).isCloseTo(0.10, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(router.estimate(List.of("nope"), 1000, 1)).isNull();
    }

    @Test
    void budgetDowngradesThenSkips() {
        // 100k input tokens + 1 batch * 4k output: opus = 0.4 + 0.08 = $0.48, sonnet = 0.2 + 0.04 = $0.24
        Map<String, String> extra = new HashMap<>(routing());
        extra.put("reviewbot.cost.max-per-review", "0.30");
        ModelRouter router = new ModelRouter(props(extra));
        ModelRouter.Route route = router.route(diffOf("src/A.java", 50), 100_000, 1);
        assertThat(route.providers()).containsExactly("sonnet");
        assertThat(route.label()).isEqualTo("budget: estimated $0.48 > $0.30, downgraded");
        assertThat(route.skip()).isNull();

        extra.put("reviewbot.cost.max-per-review", "0.10");
        assertThat(new ModelRouter(props(extra)).route(diffOf("src/A.java", 50), 100_000, 1).skip())
                .contains("$0.48 exceeds the per-review budget of $0.10");
    }

    @Test
    void reportsCostFromRecordedUsage() {
        ReviewBotProperties p = props(Map.of());
        CostReport report = CostReport.of(List.of(
                new TokenUsage("opus", "claude-opus-5-5", 10_000, 1_000),
                new TokenUsage("opus", "claude-opus-5-5", 20_000, 2_000),
                new TokenUsage("haiku", "claude-haiku-9", 1_000, 100)), p.cost(), "small change, 5 lines");
        assertThat(report.cost()).isCloseTo(0.18, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(report.describe()).isEqualTo(
                "$0.1800 (31,000 input + 3,100 output tokens; claude-opus-5-5 ×2, claude-haiku-9; no price for claude-haiku-9)");
        assertThat(p.cost().priceOf("claude-sonnet-5-5-20261201")).isPresent();
        assertThat(CostReport.EMPTY.describe()).isEmpty();

        // Prompt cache: 2,000 uncached at $4/M, 2,000 written at 1.25x, 6,000 read at 0.1x, 1,000 output at $20/M.
        CostReport cached = CostReport.of(List.of(new TokenUsage("opus", "claude-opus-5-5", 10_000, 1_000, 2_000, 6_000)),
                p.cost(), "");
        assertThat(cached.cost()).isCloseTo(0.0404, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(cached.describe()).isEqualTo("$0.0404 (10,000 input (6,000 from cache) + 1,000 output tokens; claude-opus-5-5)");
    }

    @Test
    void ledgerCollectsFromTasksItWasPropagatedTo() throws Exception {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<TokenUsage> seen;
            try (UsageLedger ledger = UsageLedger.open()) {
                CompletableFuture.supplyAsync(UsageLedger.propagate(() -> {
                    UsageLedger.record("a", "m1", 5, 1);
                    return null;
                }), executor).join();
                CompletableFuture.runAsync(() -> UsageLedger.record("x", "not-propagated", 5, 1), executor).join();
                UsageLedger.record("b", "m2", 7, 2);
                seen = ledger.entries();
            }
            assertThat(seen).extracting(TokenUsage::model).containsExactlyInAnyOrder("m1", "m2");
            UsageLedger.record("c", "m3", 1, 1); // closed: ignored
            try (UsageLedger again = UsageLedger.open()) {
                assertThat(again.entries()).isEmpty();
            }
        }
    }

    @Test
    void routedProviderKeepsTheConfiguredFallbacksBehindIt() {
        ReviewBotProperties p = props(Map.of("reviewbot.review.strategy", "fallback", "reviewbot.review.providers", "opus"));
        dev.reviewbot.llm.ProviderRegistry registry = new dev.reviewbot.llm.ProviderRegistry(p,
                (name, config) -> new dev.reviewbot.llm.LlmProvider() {
                    @Override
                    public String name() {
                        return name;
                    }

                    @Override
                    public com.fasterxml.jackson.databind.JsonNode completeJson(String system, String user,
                            dev.reviewbot.llm.JsonSchema schema) {
                        throw new UnsupportedOperationException();
                    }
                }, d -> { });
        ReviewStrategies strategies = new ReviewStrategies(p, registry, Executors.newVirtualThreadPerTaskExecutor(),
                new FindingMerger());
        assertThat(strategies.reviewExecutor(dev.reviewbot.context.RepoGuidelines.NONE, List.of("sonnet")).describe())
                .contains("sonnet").contains("opus").matches("(?s).*sonnet.*opus.*");
    }
}
