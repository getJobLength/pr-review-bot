package dev.reviewbot.llm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.reviewbot.TestSupport;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.review.ReviewSchemas;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises the real Anthropic and OpenAI SDK clients against a local HTTP server (no network), checking the request
 * shape (forced tool call / json_schema response format) and the response parsing.
 */
class SdkProvidersTest {

    private static final ObjectMapper M = new ObjectMapper();

    private HttpServer server;
    private final ConcurrentLinkedQueue<Recorded> requests = new ConcurrentLinkedQueue<>();
    private final List<Canned> responses = new ArrayList<>();

    record Recorded(String path, Map<String, String> headers, JsonNode body) {}

    record Canned(int status, String body) {}

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] in = exchange.getRequestBody().readAllBytes();
            Map<String, String> headers = new HashMap<>();
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), String.join(",", v)));
            requests.add(new Recorded(exchange.getRequestURI().getPath(), headers, M.readTree(in)));
            Canned canned;
            synchronized (responses) {
                canned = responses.size() > 1 ? responses.removeFirst() : responses.getFirst();
            }
            byte[] out = canned.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(canned.status(), out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private ReviewBotProperties.Provider provider(String type, String baseUrl, String responseFormat) {
        Map<String, String> m = new HashMap<>(Map.of(
                "reviewbot.providers.p.type", type,
                "reviewbot.providers.p.model", "test-model",
                "reviewbot.providers.p.api-key", "test-key",
                "reviewbot.providers.p.base-url", baseUrl,
                "reviewbot.providers.p.max-tokens", "1234",
                "reviewbot.providers.p.timeout", "10s"));
        if (responseFormat != null) {
            m.put("reviewbot.providers.p.response-format", responseFormat);
        }
        return TestSupport.properties(m).providers().get("p");
    }

    @Test
    void anthropicRejectsToolInputWithEmbeddedParameterMarkup() {
        responses.add(new Canned(200, """
                {"id":"msg_1","type":"message","role":"assistant","model":"test-model",
                 "content":[{"type":"tool_use","id":"toolu_1","name":"submit_pr_summary",
                   "input":{"overview":"Text.</overview>\\n<parameter name=\\"walkthrough\\">[]"}}],
                 "stop_reason":"tool_use","stop_sequence":null,
                 "usage":{"input_tokens":10,"output_tokens":20}}
                """));
        LlmProvider p = LlmProviderFactory.sdk().create("claude", provider("anthropic", baseUrl(), null));
        assertThatThrownBy(() -> p.completeJson("s", "u", ReviewSchemas.SUMMARY))
                .isInstanceOfSatisfying(LlmException.class, e -> assertThat(e.retryable()).isTrue())
                .hasMessageContaining("malformed tool call");
    }

    @Test
    void quotingParameterMarkupInAFindingIsNotAMalformedCall() throws Exception {
        ObjectMapper m = new ObjectMapper();
        JsonNode finding = m.readTree("""
                {"findings":[{"path":"A.java","line":3,"severity":"minor","category":"bug","title":"t",
                  "body":"The check looks for <parameter name=\\"walkthrough\\"> in the input.","suggestion":null}]}
                """);
        assertThat(AnthropicLlmProvider.embeddedParameter(finding, ReviewSchemas.FINDINGS.schema())).isNull();
        JsonNode mangled = m.readTree("""
                {"overview":"Text.</overview>\\n<parameter name=\\"walkthrough\\">[]"}
                """);
        assertThat(AnthropicLlmProvider.embeddedParameter(mangled, ReviewSchemas.SUMMARY.schema())).isEqualTo("walkthrough");
    }

    @Test
    void anthropicAsksForASingleToolCallAndReturnsItsInput() {
        responses.add(new Canned(200, """
                {"id":"msg_1","type":"message","role":"assistant","model":"test-model",
                 "content":[{"type":"tool_use","id":"toolu_1","name":"submit_review_findings",
                   "input":{"findings":[{"path":"A.java","line":3,"severity":"major","category":"bug",
                     "title":"t","body":"b","suggestion":null}]}}],
                 "stop_reason":"tool_use","stop_sequence":null,
                 "usage":{"input_tokens":10,"output_tokens":20}}
                """));
        LlmProvider p = LlmProviderFactory.sdk().create("claude", provider("anthropic", baseUrl(), null));

        JsonNode result = p.completeJson("system prompt", "user prompt", ReviewSchemas.FINDINGS);

        assertThat(result.path("findings").get(0).path("line").asInt()).isEqualTo(3);
        Recorded req = requests.poll();
        assertThat(req.path()).isEqualTo("/v1/messages");
        // Depending on SDK version the key travels as x-api-key or as a Bearer token.
        assertThat("test-key".equals(req.headers().get("x-api-key")) || "Bearer test-key".equals(req.headers().get("authorization")))
                .as("API key header").isTrue();
        JsonNode body = req.body();
        assertThat(body.path("model").asText()).isEqualTo("test-model");
        assertThat(body.path("max_tokens").asInt()).isEqualTo(1234);
        // One cached system block (the tool renders before it, so both are cached together).
        assertThat(body.path("system")).hasSize(1);
        assertThat(body.path("system").get(0).path("text").asText()).startsWith("system prompt");
        assertThat(body.path("system").get(0).path("cache_control").path("type").asText()).isEqualTo("ephemeral");
        assertThat(body.path("messages").get(0).path("content").asText()).isEqualTo("user prompt");
        assertThat(body.path("tool_choice").path("type").asText()).isEqualTo("auto");
        assertThat(body.path("tool_choice").path("disable_parallel_tool_use").asBoolean()).isTrue();
        assertThat(body.path("system").toString()).contains("calling the `submit_review_findings` tool");
        JsonNode tool = body.path("tools").get(0);
        assertThat(tool.path("name").asText()).isEqualTo("submit_review_findings");
        assertThat(tool.path("input_schema").path("type").asText()).isEqualTo("object");
        assertThat(tool.path("input_schema").path("required").get(0).asText()).isEqualTo("findings");
        assertThat(tool.path("input_schema").path("additionalProperties").asBoolean(true)).isFalse();
        assertThat(tool.path("input_schema").path("properties").path("findings").path("type").asText()).isEqualTo("array");
    }

    @Test
    void anthropicRecordsPromptCacheUsage() {
        responses.add(new Canned(200, """
                {"id":"msg_1","type":"message","role":"assistant","model":"test-model",
                 "content":[{"type":"tool_use","id":"toolu_1","name":"submit_review_findings","input":{"findings":[]}}],
                 "stop_reason":"tool_use","stop_sequence":null,
                 "usage":{"input_tokens":100,"output_tokens":20,"cache_creation_input_tokens":300,
                          "cache_read_input_tokens":600}}
                """));
        LlmProvider p = LlmProviderFactory.sdk().create("claude", provider("anthropic", baseUrl(), null));
        try (UsageLedger ledger = UsageLedger.open()) {
            p.completeJson("s", "u", ReviewSchemas.FINDINGS);
            assertThat(ledger.entries()).containsExactly(new TokenUsage("claude", "test-model", 1000, 20, 300, 600));
        }
    }

    @Test
    void anthropicMapsRateLimitToRetryableError() {
        responses.add(new Canned(429, "{\"type\":\"error\",\"error\":{\"type\":\"rate_limit_error\",\"message\":\"slow down\"}}"));
        LlmProvider p = LlmProviderFactory.sdk().create("claude", provider("anthropic", baseUrl(), null));
        assertThatThrownBy(() -> p.completeJson("s", "u", ReviewSchemas.FINDINGS))
                .isInstanceOfSatisfying(LlmException.class, e -> {
                    assertThat(e.status()).isEqualTo(429);
                    assertThat(e.retryable()).isTrue();
                });
        assertThat(requests).hasSize(1); // SDK retries are disabled; RetryingLlmProvider owns retries
    }

    @Test
    void anthropicTruncatedOutputIsAnError() {
        responses.add(new Canned(200, """
                {"id":"msg_1","type":"message","role":"assistant","model":"test-model",
                 "content":[{"type":"tool_use","id":"toolu_1","name":"submit_review_findings","input":{}}],
                 "stop_reason":"max_tokens","stop_sequence":null,"usage":{"input_tokens":1,"output_tokens":1}}
                """));
        LlmProvider p = LlmProviderFactory.sdk().create("claude", provider("anthropic", baseUrl(), null));
        assertThatThrownBy(() -> p.completeJson("s", "u", ReviewSchemas.FINDINGS)).hasMessageContaining("max-tokens");
    }

    @Test
    void openAiUsesJsonSchemaResponseFormat() {
        responses.add(new Canned(200, """
                {"id":"c1","object":"chat.completion","created":1,"model":"test-model",
                 "choices":[{"index":0,"finish_reason":"stop","logprobs":null,
                   "message":{"role":"assistant","refusal":null,
                     "content":"{\\"overview\\":\\"Adds X\\",\\"walkthrough\\":[],\\"risk\\":\\"low\\",\\"risk_rationale\\":\\"small\\"}"}}],
                 "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                """));
        LlmProvider p = LlmProviderFactory.sdk().create("gpt", provider("openai", baseUrl() + "/v1", null));

        JsonNode result = p.completeJson("sys", "usr", ReviewSchemas.SUMMARY);

        assertThat(result.path("risk").asText()).isEqualTo("low");
        Recorded req = requests.poll();
        assertThat(req.path()).isEqualTo("/v1/chat/completions");
        assertThat(req.headers().get("authorization")).isEqualTo("Bearer test-key");
        JsonNode body = req.body();
        assertThat(body.path("model").asText()).isEqualTo("test-model");
        assertThat(body.path("max_completion_tokens").asInt()).isEqualTo(1234);
        assertThat(body.path("messages").get(0).path("role").asText()).isEqualTo("system");
        assertThat(body.path("response_format").path("type").asText()).isEqualTo("json_schema");
        JsonNode schema = body.path("response_format").path("json_schema");
        assertThat(schema.path("name").asText()).isEqualTo("pr_summary");
        assertThat(schema.path("strict").asBoolean()).isTrue();
        assertThat(schema.path("schema").path("required").toString()).contains("overview", "risk_rationale");
    }

    @Test
    void openAiCompatibleWithJsonObjectPutsSchemaInPromptAndParsesFencedJson() {
        responses.add(new Canned(200, """
                {"id":"c1","object":"chat.completion","created":1,"model":"test-model",
                 "choices":[{"index":0,"finish_reason":"stop",
                   "message":{"role":"assistant","content":"```json\\n{\\"findings\\":[]}\\n```"}}]}
                """));
        LlmProvider p = LlmProviderFactory.sdk().create("ollama", provider("openai-compatible", baseUrl() + "/v1", "json_object"));

        assertThat(p.completeJson("sys", "usr", ReviewSchemas.FINDINGS).path("findings").isArray()).isTrue();
        JsonNode body = requests.poll().body();
        assertThat(body.path("response_format").path("type").asText()).isEqualTo("json_object");
        assertThat(body.path("max_tokens").asInt()).isEqualTo(1234);
        assertThat(body.path("messages").get(0).path("content").asText()).contains("JSON schema").contains("\"findings\"");
    }

    @Test
    void openAiServerErrorIsRetryable() {
        responses.add(new Canned(503, "{\"error\":{\"message\":\"overloaded\"}}"));
        LlmProvider p = LlmProviderFactory.sdk().create("gpt", provider("openai", baseUrl() + "/v1", null));
        assertThatThrownBy(() -> p.completeJson("s", "u", ReviewSchemas.FINDINGS))
                .isInstanceOfSatisfying(LlmException.class, e -> assertThat(e.retryable()).isTrue());
    }

    @Test
    void unknownTypeAndMissingKeysFailClearly() {
        assertThatThrownBy(() -> LlmProviderFactory.sdk().create("x", provider("bedrock", baseUrl(), null)))
                .hasMessageContaining("unknown type");
        ReviewBotProperties.Provider noKey = TestSupport.properties(Map.of(
                "reviewbot.providers.p.type", "anthropic", "reviewbot.providers.p.model", "m")).providers().get("p");
        assertThatThrownBy(() -> new AnthropicLlmProvider("p", noKey, Map.<String, String>of()::get))
                .hasMessageContaining("api-key").hasMessageContaining("ANTHROPIC_FEDERATION_RULE_ID");
    }

    @Test
    void keylessAuthNeedsRuleOrganizationAndIdentityToken() {
        Map<String, String> wif = Map.of("ANTHROPIC_FEDERATION_RULE_ID", "fdrl_1", "ANTHROPIC_ORGANIZATION_ID", "org",
                "ANTHROPIC_IDENTITY_TOKEN_FILE", "/tmp/token");
        assertThat(AnthropicLlmProvider.usesKeylessAuth(wif::get)).isTrue();
        assertThat(AnthropicLlmProvider.usesKeylessAuth(Map.of("ANTHROPIC_FEDERATION_RULE_ID", "fdrl_1",
                "ANTHROPIC_ORGANIZATION_ID", "org", "ANTHROPIC_IDENTITY_TOKEN", "jwt")::get)).isTrue();
        assertThat(AnthropicLlmProvider.usesKeylessAuth(Map.of("ANTHROPIC_PROFILE", "ci")::get)).isTrue();
        assertThat(AnthropicLlmProvider.usesKeylessAuth(Map.of("ANTHROPIC_FEDERATION_RULE_ID", "fdrl_1",
                "ANTHROPIC_ORGANIZATION_ID", "org")::get)).isFalse();
        assertThat(AnthropicLlmProvider.usesKeylessAuth(Map.of("ANTHROPIC_FEDERATION_RULE_ID", " ",
                "ANTHROPIC_ORGANIZATION_ID", "org", "ANTHROPIC_IDENTITY_TOKEN_FILE", "/tmp/token")::get)).isFalse();
    }
}
