package dev.reviewbot.review;

import java.util.List;

/** High-level description of the pull request produced by the summary model. */
public record PrSummary(String overview, List<FileChange> walkthrough, String risk, String riskRationale, String model) {

    public PrSummary {
        overview = overview == null ? "" : overview.strip();
        walkthrough = walkthrough == null ? List.of() : List.copyOf(walkthrough);
        risk = risk == null || risk.isBlank() ? "unknown" : risk.strip().toLowerCase(java.util.Locale.ROOT);
        riskRationale = riskRationale == null ? "" : riskRationale.strip();
    }

    public record FileChange(String path, String summary) {}
}
