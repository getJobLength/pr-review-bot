package dev.reviewbot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.openai.client.OpenAIClient;
import com.openai.client.okhttp.OpenAIOkHttpClient;
import com.openai.core.JsonValue;
import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIIoException;
import com.openai.errors.OpenAIRetryableException;
import com.openai.errors.OpenAIServiceException;
import com.openai.models.ResponseFormatJsonObject;
import com.openai.models.ResponseFormatJsonSchema;
import com.openai.models.chat.completions.ChatCompletion;
import com.openai.models.chat.completions.ChatCompletionCreateParams;
import com.openai.models.chat.completions.ChatCompletionMessage;
import dev.reviewbot.config.ReviewBotProperties;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * OpenAI Chat Completions with JSON-schema structured output. With {@code compatible = true} the same class talks to
 * any OpenAI-compatible endpoint (Gemini, Ollama, OpenRouter, Azure OpenAI, vLLM, ...) via {@code base-url}.
 */
public class OpenAiLlmProvider implements LlmProvider {

    private final String name;
    private final ReviewBotProperties.Provider config;
    private final boolean compatible;
    private final OpenAIClient client;

    public OpenAiLlmProvider(String name, ReviewBotProperties.Provider config, boolean compatible) {
        this.name = name;
        this.config = config;
        this.compatible = compatible;
        boolean hasBaseUrl = config.baseUrl() != null && !config.baseUrl().isBlank();
        if (compatible && !hasBaseUrl) {
            throw new IllegalStateException("Provider '" + name + "' (openai-compatible) needs a base-url");
        }
        boolean hasKey = config.apiKey() != null && !config.apiKey().isBlank();
        if (!compatible && !hasKey) {
            throw new IllegalStateException("Provider '" + name + "' (openai) has no api-key configured");
        }
        OpenAIOkHttpClient.Builder builder = OpenAIOkHttpClient.builder()
                // Local servers such as Ollama ignore the key, but the SDK requires one.
                .apiKey(hasKey ? config.apiKey() : "unused")
                .maxRetries(0) // retries are handled by RetryingLlmProvider
                .timeout(config.timeout());
        if (hasBaseUrl) {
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
        String format = config.responseFormat() == null ? "json_schema" : config.responseFormat().toLowerCase(Locale.ROOT);
        String systemPrompt = format.equals("json_schema") ? system : system + JsonExtraction.schemaInstructions(schema);
        ChatCompletionCreateParams.Builder params = ChatCompletionCreateParams.builder()
                .model(config.model())
                .addSystemMessage(systemPrompt)
                .addUserMessage(user);
        if (compatible) {
            params.maxTokens(config.maxTokens()); // widely supported by compatible servers
        } else {
            params.maxCompletionTokens(config.maxTokens());
        }
        if (config.temperature() != null) {
            params.temperature(config.temperature());
        }
        switch (format) {
            case "json_schema" -> params.responseFormat(ResponseFormatJsonSchema.builder()
                    .jsonSchema(ResponseFormatJsonSchema.JsonSchema.builder()
                            .name(schema.name())
                            .strict(config.strict())
                            .schema(toSchema(schema.schema()))
                            .build())
                    .build());
            case "json_object" -> params.responseFormat(ResponseFormatJsonObject.builder().build());
            default -> { } // "prompt": schema only in the system prompt
        }
        ChatCompletion completion;
        try {
            completion = client.chat().completions().create(params.build());
        } catch (OpenAIServiceException e) {
            throw new LlmException(name, e.statusCode(), LlmException.isRetryableStatus(e.statusCode()), "HTTP " + e.statusCode() + ": " + e.getMessage(), e);
        } catch (OpenAIIoException | OpenAIRetryableException e) {
            throw new LlmException(name, 0, true, "network error: " + e.getMessage(), e);
        } catch (OpenAIException e) {
            throw new LlmException(name, 0, false, e.getMessage(), e);
        }
        completion.usage().ifPresent(u -> UsageLedger.record(name, config.model(), u.promptTokens().orElse(0L), u.completionTokens().orElse(0L)));
        List<ChatCompletion.Choice> choices = completion.choices().orElse(List.of());
        if (choices.isEmpty()) {
            throw new LlmException(name, "no choices in response");
        }
        ChatCompletion.Choice choice = choices.get(0);
        ChatCompletionMessage message = choice.message().orElseThrow(() -> new LlmException(name, "no message in response"));
        message.refusal().ifPresent(r -> {
            throw new LlmException(name, "model refused: " + r);
        });
        if (choice.finishReason().map(ChatCompletion.Choice.FinishReason.LENGTH::equals).orElse(false)) {
            throw new LlmException(name, "output hit max-tokens (" + config.maxTokens() + "); raise reviewbot.providers." + name + ".max-tokens");
        }
        return JsonExtraction.parseObject(name, message.content().orElse(""));
    }

    private static ResponseFormatJsonSchema.JsonSchema.Schema toSchema(JsonNode schema) {
        Map<String, JsonValue> map = new LinkedHashMap<>();
        schema.properties().forEach(e -> map.put(e.getKey(), JsonValue.fromJsonNode(e.getValue())));
        return ResponseFormatJsonSchema.JsonSchema.Schema.builder().putAllAdditionalProperties(map).build();
    }
}
