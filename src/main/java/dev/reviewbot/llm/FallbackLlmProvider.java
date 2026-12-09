package dev.reviewbot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Tries providers in order and returns the first successful answer. */
public class FallbackLlmProvider implements LlmProvider {

    private static final Logger log = LoggerFactory.getLogger(FallbackLlmProvider.class);

    private final List<LlmProvider> providers;

    public FallbackLlmProvider(List<LlmProvider> providers) {
        if (providers.isEmpty()) {
            throw new IllegalArgumentException("fallback needs at least one provider");
        }
        this.providers = List.copyOf(providers);
    }

    @Override
    public String name() {
        return providers.stream().map(LlmProvider::name).collect(Collectors.joining(" > ", "fallback(", ")"));
    }

    @Override
    public JsonNode completeJson(String system, String user, JsonSchema schema) {
        return completeAttributed(system, user, schema).json();
    }

    @Override
    public Attributed completeAttributed(String system, String user, JsonSchema schema) {
        RuntimeException last = null;
        for (LlmProvider p : providers) {
            try {
                return p.completeAttributed(system, user, schema);
            } catch (RuntimeException e) {
                log.warn("Provider {} failed, trying next: {}", p.name(), e.getMessage());
                last = e;
            }
        }
        throw new LlmException(name(), 0, false, "all providers failed", last);
    }
}
