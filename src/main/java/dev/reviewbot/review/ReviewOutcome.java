package dev.reviewbot.review;

import dev.reviewbot.bitbucket.PullRequestInfo;
import java.util.List;

/** Everything a review run produced. */
public record ReviewOutcome(
        PullRequestInfo pr,
        PrSummary summary,
        String summaryError,
        List<Finding> findings,
        List<Finding> notPostedInline,
        int droppedFindings,
        int ignoredFiles,
        int reviewErrors,
        Severity minSeverity,
        String reviewModels,
        String skippedReason) {

    public ReviewOutcome {
        findings = List.copyOf(findings);
        notPostedInline = List.copyOf(notPostedInline);
    }

    public static ReviewOutcome skipped(PullRequestInfo pr, String reason) {
        return new ReviewOutcome(pr, null, null, List.of(), List.of(), 0, 0, 0, Severity.MINOR, "", reason);
    }

    public boolean isSkipped() {
        return skippedReason != null;
    }

    public ReviewOutcome withNotPostedInline(List<Finding> notPosted) {
        return new ReviewOutcome(pr, summary, summaryError, findings, notPosted, droppedFindings, ignoredFiles,
                reviewErrors, minSeverity, reviewModels, skippedReason);
    }
}
