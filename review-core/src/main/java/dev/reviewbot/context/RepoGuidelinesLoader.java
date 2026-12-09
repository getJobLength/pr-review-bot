package dev.reviewbot.context;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads repository settings from the PR's <em>destination</em> commit, so a pull request cannot rewrite the rules it
 * is reviewed against.
 *
 * <pre>
 * # .reviewbot.yml
 * profile: assertive            # or chill
 * instructions: |
 *   We use constructor injection only. Flag any field injection.
 * ignore:
 *   - "docs/**"
 * path_instructions:
 *   - path: "src/main/java/**&#47;*Controller.java"
 *     instructions: Check input validation and authorization on every endpoint.
 * auto_review:
 *   enabled: true
 *   base_branches: ["main", "release/.*"]
 *   ignore_title_keywords: ["WIP", "DO NOT REVIEW"]
 * </pre>
 *
 * {@code REVIEWBOT.md} is used verbatim as instructions.
 */
public class RepoGuidelinesLoader {

    private static final Logger log = LoggerFactory.getLogger(RepoGuidelinesLoader.class);
    private static final int MAX_CHARS = 12_000;

    private final List<String> files;
    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory());

    public RepoGuidelinesLoader(List<String> files) {
        this.files = List.copyOf(files);
    }

    public RepoGuidelines load(PullRequestHost host, PullRequestInfo pr) {
        String commit = pr.destinationCommit().isBlank() ? pr.destinationBranch() : pr.destinationCommit();
        if (commit == null || commit.isBlank()) {
            return RepoGuidelines.NONE;
        }
        Parsed parsed = new Parsed();
        for (String file : files) {
            Optional<String> content;
            try {
                content = host.getFileContent(pr.ref(), commit, file);
            } catch (RuntimeException e) {
                log.warn("Could not load {} for {}: {}", file, pr.key(), e.getMessage());
                continue;
            }
            if (content.isEmpty() || content.get().isBlank()) {
                continue;
            }
            if (file.endsWith(".yml") || file.endsWith(".yaml")) {
                parseYaml(file, content.get(), parsed);
            } else {
                parsed.instructions.append(content.get().strip()).append("\n\n");
            }
        }
        String text = parsed.instructions.toString().strip();
        if (text.length() > MAX_CHARS) {
            text = text.substring(0, MAX_CHARS) + "\n(guidelines truncated)";
        }
        return new RepoGuidelines(text, parsed.ignore, parsed.pathInstructions, parsed.autoReview, parsed.profile);
    }

    private static final class Parsed {
        final StringBuilder instructions = new StringBuilder();
        final List<String> ignore = new ArrayList<>();
        final List<RepoGuidelines.PathInstruction> pathInstructions = new ArrayList<>();
        RepoGuidelines.AutoReview autoReview = RepoGuidelines.AutoReview.DEFAULT;
        String profile;
    }

    private void parseYaml(String file, String content, Parsed parsed) {
        try {
            JsonNode root = yaml.readTree(content);
            if (root == null) {
                return;
            }
            // Accept both top-level keys and a "reviews:" section.
            JsonNode reviews = root.path("reviews");
            JsonNode section = reviews.isObject() ? reviews : root;
            String text = first(root, section, "instructions").asText("");
            if (!text.isBlank()) {
                parsed.instructions.append(text.strip()).append("\n\n");
            }
            first(root, section, "ignore").forEach(n -> parsed.ignore.add(n.asText()));
            first(root, section, "path_filters").forEach(n -> {
                String p = n.asText();
                if (p.startsWith("!")) {
                    parsed.ignore.add(p.substring(1));
                }
            });
            for (JsonNode pi : first(root, section, "path_instructions")) {
                String path = pi.path("path").asText("");
                String instr = pi.path("instructions").asText("");
                if (!path.isBlank() && !instr.isBlank()) {
                    parsed.pathInstructions.add(new RepoGuidelines.PathInstruction(path, instr));
                }
            }
            JsonNode auto = first(root, section, "auto_review");
            if (auto.isObject()) {
                List<String> branches = new ArrayList<>();
                auto.path("base_branches").forEach(n -> branches.add(n.asText()));
                List<String> keywords = new ArrayList<>();
                auto.path("ignore_title_keywords").forEach(n -> keywords.add(n.asText()));
                parsed.autoReview = new RepoGuidelines.AutoReview(auto.path("enabled").asBoolean(true), branches, keywords);
            }
            String profile = first(root, section, "profile").asText(null);
            if (profile != null) {
                parsed.profile = profile;
            }
        } catch (Exception e) {
            log.warn("Ignoring invalid {}: {}", file, e.getMessage());
        }
    }

    private static JsonNode first(JsonNode root, JsonNode section, String key) {
        JsonNode n = section.path(key);
        return n.isMissingNode() || n.isNull() ? root.path(key) : n;
    }
}
