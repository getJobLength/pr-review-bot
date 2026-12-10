package dev.reviewbot.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import dev.reviewbot.TestSupport;
import dev.reviewbot.config.ReviewBotProperties;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RetryAndFallbackTest {

    @org.junit.jupiter.api.Test
    void recognisesAccountProblems() {
        assertThat(LlmException.isAccessProblem(401, "HTTP 401: invalid x-api-key")).isTrue();
        assertThat(LlmException.isAccessProblem(403, "")).isTrue();
        assertThat(LlmException.isAccessProblem(400, "Your credit balance is too low")).isTrue();
        assertThat(LlmException.isAccessProblem(400, "max_tokens too large")).isFalse();
        assertThat(LlmException.isAccessProblem(500, "overloaded")).isFalse();
        LlmException quota = new LlmException("gpt", 429, true, "insufficient_quota: You exceeded your current quota", null);
        assertThat(quota.retryable()).isFalse();
        assertThat(LlmException.isAccessProblem(new RuntimeException("all providers failed", quota))).isTrue();
        assertThat(new LlmException("x", 429, true, "rate limited", null).retryable()).isTrue();
    }

    private static final JsonSchema SCHEMA = new JsonSchema("s", "d", JsonNodeFactory.instance.objectNode());
    private final ReviewBotProperties.Retry retry = TestSupport.properties(Map.of(
            "reviewbot.retry.max-attempts", "3",
            "reviewbot.retry.initial-backoff", "1s",
            "reviewbot.retry.max-backoff", "3s")).retry();

    private static LlmProvider scripted(String name, AtomicInteger calls, RuntimeException... failures) {
        return new LlmProvider() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public JsonNode completeJson(String system, String user, JsonSchema schema) {
                int n = calls.getAndIncrement();
                if (n < failures.length) {
                    throw failures[n];
                }
                return JsonNodeFactory.instance.objectNode().put("from", name);
            }
        };
    }

    @Test
    void retriesRetryableErrorsWithExponentialBackoff() {
        AtomicInteger calls = new AtomicInteger();
        List<Duration> sleeps = new ArrayList<>();
        LlmProvider p = new RetryingLlmProvider(scripted("p", calls,
                new LlmException("p", 429, true, "rate limited", null),
                new LlmException("p", 503, true, "unavailable", null)), retry, sleeps::add);

        assertThat(p.completeJson("s", "u", SCHEMA).path("from").asText()).isEqualTo("p");
        assertThat(calls).hasValue(3);
        assertThat(sleeps).hasSize(2);
        assertThat(sleeps.get(0).toMillis()).isBetween(800L, 1200L);
        assertThat(sleeps.get(1).toMillis()).isBetween(1600L, 2400L);
    }

    @Test
    void doesNotRetryNonRetryableErrorsAndGivesUpAfterMaxAttempts() {
        AtomicInteger calls = new AtomicInteger();
        LlmProvider bad = new RetryingLlmProvider(scripted("p", calls, new LlmException("p", 400, false, "bad request", null)), retry, d -> { });
        assertThatThrownBy(() -> bad.completeJson("s", "u", SCHEMA)).hasMessageContaining("bad request");
        assertThat(calls).hasValue(1);

        AtomicInteger calls2 = new AtomicInteger();
        RuntimeException e = new LlmException("p", 500, true, "down", null);
        LlmProvider down = new RetryingLlmProvider(scripted("p", calls2, e, e, e, e), retry, d -> { });
        assertThatThrownBy(() -> down.completeJson("s", "u", SCHEMA)).hasMessageContaining("down");
        assertThat(calls2).hasValue(3);
    }

    @Test
    void backoffIsCapped() {
        RetryingLlmProvider p = new RetryingLlmProvider(scripted("p", new AtomicInteger()), retry, d -> { });
        assertThat(p.backoff(10).toMillis()).isLessThanOrEqualTo(3600L);
    }

    @Test
    void fallbackUsesNextProviderAndReportsWhoAnswered() {
        AtomicInteger a = new AtomicInteger();
        AtomicInteger b = new AtomicInteger();
        FallbackLlmProvider fallback = new FallbackLlmProvider(List.of(
                scripted("first", a, new LlmException("first", 0, false, "invalid json", null)),
                scripted("second", b)));

        LlmProvider.Attributed answer = fallback.completeAttributed("s", "u", SCHEMA);
        assertThat(answer.provider()).isEqualTo("second");
        assertThat(answer.json().path("from").asText()).isEqualTo("second");
        assertThat(fallback.name()).isEqualTo("fallback(first > second)");
    }

    @Test
    void fallbackFailsWhenAllFail() {
        FallbackLlmProvider fallback = new FallbackLlmProvider(List.of(
                scripted("a", new AtomicInteger(), new IllegalStateException("x")),
                scripted("b", new AtomicInteger(), new IllegalStateException("y"))));
        assertThatThrownBy(() -> fallback.completeJson("s", "u", SCHEMA)).isInstanceOf(LlmException.class)
                .hasMessageContaining("all providers failed").hasRootCauseMessage("y");
    }

    @Test
    void jsonExtractionHandlesFencesAndProse() {
        assertThat(JsonExtraction.parseObject("p", "```json\n{\"a\":1}\n```").path("a").asInt()).isEqualTo(1);
        assertThat(JsonExtraction.parseObject("p", "Here you go: {\"a\":2} hope it helps").path("a").asInt()).isEqualTo(2);
        assertThatThrownBy(() -> JsonExtraction.parseObject("p", "no json")).isInstanceOf(LlmException.class);
    }

    @Test
    void retryableStatusClassification() {
        assertThat(LlmException.isRetryableStatus(429)).isTrue();
        assertThat(LlmException.isRetryableStatus(529)).isTrue();
        assertThat(LlmException.isRetryableStatus(500)).isTrue();
        assertThat(LlmException.isRetryableStatus(400)).isFalse();
        assertThat(LlmException.isRetryableStatus(401)).isFalse();
    }
}
