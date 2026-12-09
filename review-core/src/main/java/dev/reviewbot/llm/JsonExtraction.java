package dev.reviewbot.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Extracts a JSON object from model text that may be wrapped in Markdown fences or prose. */
public final class JsonExtraction {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private JsonExtraction() {}

    public static JsonNode parseObject(String provider, String text) {
        if (text == null || text.isBlank()) {
            throw new LlmException(provider, "empty response");
        }
        String s = text.strip();
        if (s.startsWith("```")) {
            int firstNewline = s.indexOf('\n');
            int lastFence = s.lastIndexOf("```");
            if (firstNewline > 0 && lastFence > firstNewline) {
                s = s.substring(firstNewline + 1, lastFence).strip();
            }
        }
        try {
            return MAPPER.readTree(s);
        } catch (Exception direct) {
            int start = s.indexOf('{');
            int end = s.lastIndexOf('}');
            if (start >= 0 && end > start) {
                try {
                    return MAPPER.readTree(s.substring(start, end + 1));
                } catch (Exception ignored) {
                    // fall through
                }
            }
            throw new LlmException(provider, 0, false, "response is not valid JSON", direct);
        }
    }

    public static String schemaInstructions(JsonSchema schema) {
        return "\n\nRespond with a single JSON object only (no prose, no Markdown fences) that conforms to this JSON schema:\n"
                + schema.schema().toPrettyString();
    }
}
