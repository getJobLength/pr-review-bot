package dev.reviewbot.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.JsonValue;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicRetryableException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoiceAuto;
import com.fasterxml.jackson.databind.JsonNode;
import dev.reviewbot.config.ReviewBotProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Anthropic Messages API. Structured output is obtained by offering one tool whose input schema is the requested
 * schema and telling the model to call it; the tool input is the answer. The tool choice stays {@code auto} because
 * current models (Opus 5.5, Sonnet 5.5, Fable 5.1+) reject a forced {@code tool_choice} with HTTP 400. A JSON text
 * answer is accepted as a fallback.
 */
public class AnthropicLlmProvider implements LlmProvider {

    private final String name;
    private final ReviewBotProperties.Provider config;
    private final AnthropicClient client;

    public AnthropicLlmProvider(String name, ReviewBotProperties.Provider config) {
        this(name, config, System::getenv);
    }

    AnthropicLlmProvider(String name, ReviewBotProperties.Provider config, java.util.function.UnaryOperator<String> env) {
        this.name = name;
        this.config = config;
        AnthropicOkHttpClient.Builder builder = AnthropicOkHttpClient.builder();
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            builder.apiKey(config.apiKey());
        } else if (usesKeylessAuth(env)) {
            // Workload identity federation or a config profile: the SDK exchanges an identity token for short-lived
            // access tokens and refreshes them itself (docs/keyless-auth.md).
            builder.fromEnv();
        } else {
            throw new IllegalStateException("Provider '" + name + "' (anthropic) has no api-key configured, and no "
                    + "keyless auth (ANTHROPIC_FEDERATION_RULE_ID, ANTHROPIC_ORGANIZATION_ID and "
                    + "ANTHROPIC_IDENTITY_TOKEN_FILE, or ANTHROPIC_PROFILE) is set up");
        }
        builder.maxRetries(0) // retries are handled by RetryingLlmProvider
                .timeout(config.timeout());
        if (config.baseUrl() != null && !config.baseUrl().isBlank()) {
            builder.baseUrl(config.baseUrl());
        }
        this.client = builder.build();
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public JsonNode completeJson(String system, String user, JsonSchema schema) {
        String toolName = "submit_" + schema.name();
        Tool tool = Tool.builder()
                .name(toolName)
                .description(schema.description() == null ? "Submit the result." : schema.description())
                .inputSchema(toInputSchema(schema.schema()))
                .build();
        MessageCreateParams.Builder params = MessageCreateParams.builder()
                .model(config.model())
                .maxTokens(config.maxTokens())
                // The system prompt (with the tool before it) is the same for every batch of a review and for later
                // reviews of the repository, so it is cached; the per-batch diff in the user message is not.
                .systemOfTextBlockParams(List.of(TextBlockParam.builder()
                        .text(system + "\n\nSubmit your answer by calling the `" + toolName
                                + "` tool exactly once, with the complete result as its input. Do not answer in plain text.")
                        .cacheControl(CacheControlEphemeral.builder().build())
                        .build()))
                .addUserMessage(user)
                .addTool(tool)
                .toolChoice(ToolChoiceAuto.builder().disableParallelToolUse(true).build());
        if (config.temperature() != null) {
            // Not exposed by this SDK version (newer models reject sampling parameters); sent raw if configured.
            params.putAdditionalBodyProperty("temperature", JsonValue.from(config.temperature()));
        }
        Message message;
        try {
            message = client.messages().create(params.build());
        } catch (AnthropicServiceException e) {
            throw new LlmException(name, e.statusCode(), LlmException.isRetryableStatus(e.statusCode()), "HTTP " + e.statusCode() + ": " + e.getMessage(), e);
        } catch (AnthropicIoException | AnthropicRetryableException e) {
            throw new LlmException(name, 0, true, "network error: " + e.getMessage(), e);
        } catch (AnthropicException e) {
            throw new LlmException(name, 0, false, e.getMessage(), e);
        }
        long cacheWrite = message.usage().cacheCreationInputTokens().orElse(0L);
        long cacheRead = message.usage().cacheReadInputTokens().orElse(0L);
        UsageLedger.record(new TokenUsage(name, config.model(), message.usage().inputTokens() + cacheWrite + cacheRead,
                message.usage().outputTokens(), cacheWrite, cacheRead));
        if (message.stopReason().map(StopReason.MAX_TOKENS::equals).orElse(false)) {
            throw new LlmException(name, "output hit max-tokens (" + config.maxTokens() + "); raise reviewbot.providers." + name + ".max-tokens");
        }
        for (ContentBlock block : message.content()) {
            if (block.toolUse().isPresent()) {
                JsonNode input = block.toolUse().get()._input().convert(JsonNode.class);
                String embedded = embeddedParameter(input, schema.schema());
                if (embedded != null) {
                    // Seen in practice: the model wrote the remaining tool parameters as markup inside one string.
                    throw new LlmException(name, 0, true,
                            "malformed tool call (parameter '" + embedded + "' embedded in a string value)", null);
                }
                return input;
            }
        }
        // The model answered in text instead of calling the tool; accept a JSON text answer as a last resort.
        StringBuilder text = new StringBuilder();
        for (ContentBlock block : message.content()) {
            block.text().ifPresent(t -> text.append(t.text()));
        }
        return JsonExtraction.parseObject(name, text.toString());
    }

    /**
     * Detects a tool call where the model wrote later parameters as {@code <parameter name="x">} markup inside an
     * earlier string value: a top-level property is missing (or null) and some string mentions that markup for it.
     * Code that merely quotes such markup (for example in a review finding) does not trigger this, because then every
     * property is present. Returns the embedded property name, or null.
     */
    static String embeddedParameter(JsonNode input, JsonNode schema) {
        if (input == null || !input.isObject()) {
            return null;
        }
        String text = input.toString();
        for (var it = schema.path("properties").fieldNames(); it.hasNext(); ) {
            String property = it.next();
            JsonNode value = input.get(property);
            if ((value == null || value.isNull()) && text.contains("<parameter name=\\\"" + property + "\\\">")) {
                return property;
            }
        }
        return null;
    }

    /** Whether the environment has what the SDK needs to authenticate without an API key. */
    static boolean usesKeylessAuth(java.util.function.UnaryOperator<String> env) {
        if (present(env.apply("ANTHROPIC_PROFILE"))) {
            return true;
        }
        return present(env.apply("ANTHROPIC_FEDERATION_RULE_ID")) && present(env.apply("ANTHROPIC_ORGANIZATION_ID"))
                && (present(env.apply("ANTHROPIC_IDENTITY_TOKEN_FILE")) || present(env.apply("ANTHROPIC_IDENTITY_TOKEN")));
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    static Tool.InputSchema toInputSchema(JsonNode schema) {
        Tool.InputSchema.Builder b = Tool.InputSchema.builder().type(JsonValue.from("object"));
        Map<String, JsonValue> props = new LinkedHashMap<>();
        schema.path("properties").properties().forEach(e -> props.put(e.getKey(), JsonValue.fromJsonNode(e.getValue())));
        b.properties(Tool.InputSchema.Properties.builder().putAllAdditionalProperties(props).build());
        List<String> required = new ArrayList<>();
        schema.path("required").forEach(r -> required.add(r.asText()));
        b.required(required);
        schema.properties().forEach(e -> {
            if (!List.of("type", "properties", "required").contains(e.getKey())) {
                b.putAdditionalProperty(e.getKey(), JsonValue.fromJsonNode(e.getValue()));
            }
        });
        return b.build();
    }
}
