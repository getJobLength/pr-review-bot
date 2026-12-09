package dev.reviewbot.review;

import java.util.List;
import java.util.Locale;

/**
 * High-level description of the pull request produced by the summary model.
 *
 * @param overview        walkthrough paragraph for reviewers
 * @param walkthrough     changes grouped into cohorts of related files
 * @param highlights      release-note style bullets for the PR description (kind: new_feature, bug_fix, ...)
 * @param sequenceDiagram Mermaid {@code sequenceDiagram} source, or empty
 * @param effort          estimated review effort, 1 (trivial) to 5 (very complex); 0 when unknown
 * @param effortMinutes   estimated review time in minutes; 0 when unknown
 */
public record PrSummary(String overview, List<FileChange> walkthrough, String risk, String riskRationale, String model,
        List<Highlight> highlights, String sequenceDiagram, int effort, int effortMinutes) {

    public PrSummary {
        overview = overview == null ? "" : overview.strip();
        walkthrough = walkthrough == null ? List.of() : List.copyOf(walkthrough);
        risk = risk == null || risk.isBlank() ? "unknown" : risk.strip().toLowerCase(Locale.ROOT);
        riskRationale = riskRationale == null ? "" : riskRationale.strip();
        highlights = highlights == null ? List.of() : List.copyOf(highlights);
        sequenceDiagram = sequenceDiagram == null ? "" : sequenceDiagram.strip();
        effort = Math.max(0, Math.min(5, effort));
        effortMinutes = Math.max(0, effortMinutes);
    }

    public PrSummary(String overview, List<FileChange> walkthrough, String risk, String riskRationale, String model) {
        this(overview, walkthrough, risk, riskRationale, model, List.of(), "", 0, 0);
    }

    /** One row of the changes table: a cohort of related files and what changed in them. */
    public record FileChange(List<String> paths, String summary) {

        public FileChange {
            paths = paths == null ? List.of() : List.copyOf(paths);
            summary = summary == null ? "" : summary.strip();
        }

        public FileChange(String path, String summary) {
            this(List.of(path), summary);
        }
    }

    public record Highlight(String kind, String text) {

        public String label() {
            return switch (kind == null ? "" : kind) {
                case "new_feature" -> "New Features";
                case "bug_fix" -> "Bug Fixes";
                case "enhancement" -> "Improvements";
                case "refactor" -> "Refactor";
                case "performance" -> "Performance";
                case "security" -> "Security";
                case "tests" -> "Tests";
                case "documentation" -> "Documentation";
                default -> "Chores";
            };
        }
    }
}
