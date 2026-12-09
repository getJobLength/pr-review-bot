package dev.reviewbot.review;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/** Lenient conversion of model JSON into {@link Finding}s and {@link PrSummary}. */
public final class FindingParser {

    private FindingParser() {}

    public static List<Finding> parse(JsonNode json, String model) {
        List<Finding> result = new ArrayList<>();
        JsonNode items = json == null ? null : json.isArray() ? json : json.path("findings");
        if (items == null || !items.isArray()) {
            return result;
        }
        for (JsonNode f : items) {
            String path = f.path("path").asText("").strip();
            int line = f.path("line").asInt(0); // also accepts numeric strings
            if (path.isEmpty() || line <= 0) {
                continue;
            }
            JsonNode suggestion = f.path("suggestion");
            List<String> models = new ArrayList<>();
            f.path("models").forEach(m -> models.add(m.asText()));
            if (models.isEmpty() && model != null) {
                models.add(model);
            }
            result.add(new Finding(
                    path,
                    line,
                    Severity.parse(f.path("severity").asText(null)),
                    Category.parse(f.path("category").asText(null)),
                    f.path("title").asText(""),
                    f.path("body").asText(""),
                    suggestion.isTextual() ? suggestion.asText() : null,
                    models));
        }
        return result;
    }

    public static PrSummary parseSummary(JsonNode json, String model) {
        List<PrSummary.FileChange> changes = new ArrayList<>();
        for (JsonNode c : json.path("walkthrough")) {
            changes.add(new PrSummary.FileChange(c.path("path").asText(""), c.path("summary").asText("")));
        }
        return new PrSummary(json.path("overview").asText(""), changes, json.path("risk").asText(null),
                json.path("risk_rationale").asText(""), model);
    }
}
