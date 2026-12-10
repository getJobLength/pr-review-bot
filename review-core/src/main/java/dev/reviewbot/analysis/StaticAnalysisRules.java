package dev.reviewbot.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.review.Severity;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-repository settings from the {@code static_analysis} section of {@code .reviewbot.yml}:
 *
 * <pre>
 * static_analysis:
 *   enabled: true            # false: ignore all reports for this repository
 *   min_severity: minor      # results below this are not posted (they still go to the model as context)
 *   ignore_rules: [MagicNumber, "PMD:LongVariable"]
 * </pre>
 */
public record StaticAnalysisRules(boolean enabled, Severity minSeverity, Set<String> ignoreRules) {

    private static final Logger log = LoggerFactory.getLogger(StaticAnalysisRules.class);
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    public StaticAnalysisRules {
        ignoreRules = ignoreRules == null ? Set.of() : Set.copyOf(ignoreRules);
    }

    public static StaticAnalysisRules defaults(Severity minSeverity) {
        return new StaticAnalysisRules(true, minSeverity, Set.of());
    }

    /** Whether a result's rule is ignored, as {@code Rule} or {@code Tool:Rule} (case-insensitive). */
    public boolean ignores(AnalyzerFinding f) {
        for (String r : ignoreRules) {
            if (r.equalsIgnoreCase(f.rule()) || r.equalsIgnoreCase(f.tool() + ":" + f.rule())) {
                return true;
            }
        }
        return false;
    }

    /** Reads the YAML guideline files from the target branch; missing or invalid settings keep the defaults. */
    public static StaticAnalysisRules load(PullRequestHost host, PullRequestInfo pr, List<String> files, StaticAnalysisRules defaults) {
        String commit = pr.destinationCommit().isBlank() ? pr.destinationBranch() : pr.destinationCommit();
        if (commit == null || commit.isBlank()) {
            return defaults;
        }
        for (String file : files) {
            if (!file.endsWith(".yml") && !file.endsWith(".yaml")) {
                continue;
            }
            try {
                Optional<String> content = host.getFileContent(pr.ref(), commit, file);
                if (content.isEmpty() || content.get().isBlank()) {
                    continue;
                }
                JsonNode root = YAML.readTree(content.get());
                JsonNode section = root == null ? null : root.path("reviews").isObject()
                        && root.path("reviews").has("static_analysis") ? root.path("reviews").path("static_analysis")
                        : root.path("static_analysis");
                if (section == null || section.isMissingNode()) {
                    continue;
                }
                if (section.isBoolean()) {
                    return new StaticAnalysisRules(section.asBoolean(), defaults.minSeverity(), defaults.ignoreRules());
                }
                Set<String> ignore = new HashSet<>(defaults.ignoreRules());
                section.path("ignore_rules").forEach(n -> ignore.add(n.asText().strip()));
                Severity min = defaults.minSeverity();
                if (section.hasNonNull("min_severity")) {
                    min = Severity.valueOf(section.path("min_severity").asText().strip().toUpperCase(Locale.ROOT));
                }
                return new StaticAnalysisRules(section.path("enabled").asBoolean(true), min, ignore);
            } catch (Exception e) {
                log.warn("Ignoring invalid static_analysis settings in {}: {}", file, e.getMessage());
            }
        }
        return defaults;
    }
}
