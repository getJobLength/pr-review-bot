package dev.reviewbot.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.reviewbot.TestSupport;
import dev.reviewbot.review.ReviewSchemas;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class ConcurrencyLimitTest {

    /** Counts calls in flight and remembers the highest count. */
    private static final class Busy implements LlmProvider {
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger peak = new AtomicInteger();
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public String name() {
            return "busy";
        }

        @Override
        public JsonNode completeJson(String system, String user, JsonSchema schema) {
            int now = inFlight.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            calls.incrementAndGet();
            try {
                Thread.sleep(30);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
            }
            return JsonNodeFactory.instance.objectNode();
        }
    }

    private static int peakWith(LlmProvider provider, Busy busy, int calls) {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<JsonNode>> futures = new ArrayList<>();
            for (int i = 0; i < calls; i++) {
                futures.add(CompletableFuture.supplyAsync(() -> provider.completeJson("s", "u", ReviewSchemas.FINDINGS), executor));
            }
            futures.forEach(CompletableFuture::join);
        }
        assertThat(busy.calls.get()).isEqualTo(calls);
        return busy.peak.get();
    }

    @Test
    void atMostTheConfiguredNumberOfCallsRunAtOnce() {
        Busy busy = new Busy();
        assertThat(peakWith(ConcurrencyLimitedLlmProvider.limit(busy, 2), busy, 8)).isEqualTo(2);

        Busy unlimited = new Busy();
        assertThat(ConcurrencyLimitedLlmProvider.limit(unlimited, 0)).isSameAs(unlimited);
        assertThat(peakWith(unlimited, unlimited, 8)).isGreaterThan(2);

        assertThatThrownBy(() -> new ConcurrencyLimitedLlmProvider(busy, 0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void theRegistryAppliesMaxConcurrentFromTheConfiguration() {
        Busy busy = new Busy();
        ProviderRegistry registry = new ProviderRegistry(TestSupport.properties(Map.of(
                "reviewbot.providers.p.type", "fake",
                "reviewbot.providers.p.max-concurrent", "1")), (name, config) -> busy, d -> { });

        assertThat(peakWith(registry.get("p"), busy, 5)).isEqualTo(1);
        assertThat(registry.get("p").name()).isEqualTo("busy");
    }

    @Test
    void aFailingCallFreesItsSlot() {
        LlmProvider failing = new LlmProvider() {
            @Override
            public String name() {
                return "failing";
            }

            @Override
            public JsonNode completeJson(String system, String user, JsonSchema schema) {
                throw new LlmException("failing", "boom");
            }
        };
        LlmProvider limited = ConcurrencyLimitedLlmProvider.limit(failing, 1);
        for (int i = 0; i < 3; i++) { // would block forever on the second call if the slot leaked
            assertThatThrownBy(() -> limited.completeJson("s", "u", ReviewSchemas.FINDINGS)).hasMessageContaining("boom");
        }
    }
}
