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

    public static final JsonSchema CHAT = new JsonSchema("chat_reply",
            "Submit the reply to the comment.", chatSchema());

    public static final JsonSchema RESOLVED = new JsonSchema("fix_check",
            "Submit whether the review comment has been addressed.", resolvedSchema());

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
        ObjectNode change = object("paths", "summary");
        ObjectNode paths = M.createObjectNode();
        paths.put("type", "array");
        paths.set("items", string("File path."));
        paths.put("description", "Related files changed for the same purpose (one or more).");
        ((ObjectNode) change.get("properties")).set("paths", paths);
        ((ObjectNode) change.get("properties")).set("summary", string("One or two sentences on what changed in these files and why."));

        ObjectNode highlight = object("kind", "text");
        ((ObjectNode) highlight.get("properties")).set("kind", enumOf("Kind of change.", "new_feature", "bug_fix",
                "enhancement", "refactor", "performance", "security", "tests", "documentation", "chore"));
        ((ObjectNode) highlight.get("properties")).set("text", string("One release-note style sentence for end users or maintainers."));

        ObjectNode root = object("overview", "walkthrough", "highlights", "sequence_diagram", "effort", "effort_minutes",
                "risk", "risk_rationale");
        ObjectNode p = (ObjectNode) root.get("properties");
        p.set("overview", string("Walkthrough: one Markdown paragraph (3-6 sentences) on what the pull request does and why."));
        ObjectNode walkthrough = M.createObjectNode();
        walkthrough.put("type", "array");
        walkthrough.put("description", "Changes grouped into cohorts of related files; every changed file appears once.");
        walkthrough.set("items", change);
        p.set("walkthrough", walkthrough);
        ObjectNode highlights = M.createObjectNode();
        highlights.put("type", "array");
        highlights.put("description", "1-6 release-note bullets summarising the user-visible effect.");
        highlights.set("items", highlight);
        p.set("highlights", highlights);
        p.set("sequence_diagram", string("A Mermaid sequenceDiagram (source only, no code fence) showing the main "
                + "interaction the change introduces or modifies between components; empty string when the change has no "
                + "meaningful control flow (docs, config, small fixes)."));
        p.set("effort", integer("Estimated review effort from 1 (trivial) to 5 (very complex)."));
        p.set("effort_minutes", integer("Estimated minutes an experienced reviewer needs."));
        p.set("risk", enumOf("Overall risk of merging.", "low", "medium", "high"));
        p.set("risk_rationale", string("One sentence explaining the risk level."));
        return root;
    }

    private static ObjectNode resolvedSchema() {
        ObjectNode root = object("fixed", "explanation");
        ObjectNode props = (ObjectNode) root.get("properties");
        props.putObject("fixed").put("type", "boolean")
                .put("description", "True only if the current code no longer has the problem the comment describes.");
        props.set("explanation", string("One short sentence: what changed, or what is still wrong."));
        return root;
    }

    private static ObjectNode chatSchema() {
        ObjectNode root = object("reply", "learning", "learning_path");
        ObjectNode p = (ObjectNode) root.get("properties");
        p.set("reply", string("The answer in Markdown."));
        p.set("learning", string("Only when the developer rejects your review comment because of how their team works "
                + "(a convention, a deliberate choice, 'we don't do it this way', 'won't fix'): that preference as one "
                + "general instruction for future reviews, in the imperative. Otherwise an empty string."));
        p.set("learning_path", string("A glob the learning is limited to (for example 'src/test/**'), or an empty "
                + "string when it applies to the whole repository."));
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
