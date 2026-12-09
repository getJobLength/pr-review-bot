package dev.reviewbot.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.reviewbot.llm.JsonSchema;
import java.util.Arrays;

/** JSON schemas for structured model output (strict-mode compatible). */
public final class ReviewSchemas {

    private static final ObjectMapper M = new ObjectMapper();

    public static final JsonSchema FINDINGS = new JsonSchema("review_findings",
            "Submit the review findings for the diff. Use an empty list when there is nothing worth commenting on.",
            findingsSchema());

    public static final JsonSchema SUMMARY = new JsonSchema("pr_summary",
            "Submit the pull request summary.", summarySchema());

    private ReviewSchemas() {}

    private static ObjectNode findingsSchema() {
        ObjectNode finding = object("path", "line", "severity", "category", "title", "body", "suggestion");
        ObjectNode p = (ObjectNode) finding.get("properties");
        p.set("path", string("File path exactly as shown after 'File:' in the diff."));
        p.set("line", integer("Line number in the NEW file, taken from the left column of the diff; must be an added (+) or context line."));
        p.set("severity", enumOf("How serious the problem is.", "critical", "major", "minor", "nit"));
        p.set("category", enumOf("Kind of problem.", "bug", "security", "performance", "maintainability", "style"));
        p.set("title", string("One-line summary of the problem."));
        p.set("body", string("Explanation in Markdown: what is wrong, why it matters, how to fix it."));
        ObjectNode suggestion = M.createObjectNode();
        suggestion.set("type", M.createArrayNode().add("string").add("null"));
        suggestion.put("description", "Optional replacement code for exactly the commented line (and directly following lines if needed), "
                + "without diff markers or line numbers; null when not applicable.");
        p.set("suggestion", suggestion);

        ObjectNode root = object("findings");
        ObjectNode findings = M.createObjectNode();
        findings.put("type", "array");
        findings.set("items", finding);
        ((ObjectNode) root.get("properties")).set("findings", findings);
        return root;
    }

    private static ObjectNode summarySchema() {
        ObjectNode change = object("path", "summary");
        ((ObjectNode) change.get("properties")).set("path", string("File path."));
        ((ObjectNode) change.get("properties")).set("summary", string("One sentence on what changed in this file."));

        ObjectNode root = object("overview", "walkthrough", "risk", "risk_rationale");
        ObjectNode p = (ObjectNode) root.get("properties");
        p.set("overview", string("2-5 sentence Markdown overview of what the pull request does and why."));
        ObjectNode walkthrough = M.createObjectNode();
        walkthrough.put("type", "array");
        walkthrough.set("items", change);
        p.set("walkthrough", walkthrough);
        p.set("risk", enumOf("Overall risk of merging.", "low", "medium", "high"));
        p.set("risk_rationale", string("One sentence explaining the risk level."));
        return root;
    }

    private static ObjectNode object(String... required) {
        ObjectNode o = M.createObjectNode();
        o.put("type", "object");
        o.putObject("properties");
        ArrayNode req = o.putArray("required");
        Arrays.stream(required).forEach(req::add);
        o.put("additionalProperties", false);
        return o;
    }

    private static ObjectNode string(String description) {
        ObjectNode o = M.createObjectNode();
        o.put("type", "string");
        o.put("description", description);
        return o;
    }

    private static ObjectNode integer(String description) {
        ObjectNode o = M.createObjectNode();
        o.put("type", "integer");
        o.put("description", description);
        return o;
    }

    private static ObjectNode enumOf(String description, String... values) {
        ObjectNode o = string(description);
        ArrayNode e = o.putArray("enum");
        Arrays.stream(values).forEach(e::add);
        return o;
    }
}
