package dev.reviewbot.llm;

import dev.reviewbot.config.ReviewBotProperties;

/** Creates a raw (non-retrying) provider from its configuration. Replace this bean to plug in other backends. */
@FunctionalInterface
public interface LlmProviderFactory {

    LlmProvider create(String name, ReviewBotProperties.Provider config);

    /** Default factory backed by the official Anthropic and OpenAI Java SDKs. */
    static LlmProviderFactory sdk() {
        return (name, config) -> {
            String type = config.type() == null ? "" : config.type().strip().toLowerCase(java.util.Locale.ROOT);
            return switch (type) {
                case "anthropic" -> new AnthropicLlmProvider(name, config);
                case "openai" -> new OpenAiLlmProvider(name, config, false);
                case "openai-compatible", "openai_compatible" -> new OpenAiLlmProvider(name, config, true);
                default -> throw new IllegalStateException("Provider '" + name + "' has unknown type '" + config.type()
                        + "' (expected anthropic, openai or openai-compatible)");
            };
        };
    }
}
