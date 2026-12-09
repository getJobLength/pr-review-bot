package dev.reviewbot.llm;

import com.fasterxml.jackson.databind.JsonNode;

/** A model endpoint that answers with JSON conforming to a schema. Implementations must be thread-safe. */
public interface LlmProvider {

    /** Configured provider name (for example {@code claude-opus}); used for attribution and logs. */
    String name();

    JsonNode completeJson(String system, String user, JsonSchema schema);

    /** Like {@link #completeJson} but also says which concrete provider answered (relevant for fallbacks). */
    default Attributed completeAttributed(String system, String user, JsonSchema schema) {
        return new Attributed(completeJson(system, user, schema), name());
    }

    record Attributed(JsonNode json, String provider) {}
}
