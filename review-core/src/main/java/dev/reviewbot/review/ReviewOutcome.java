package dev.reviewbot.review;

import dev.reviewbot.host.PullRequestInfo;
import java.util.List;

/**
 * Everything a review run produced.
 *
 * @param findings        actionable findings, posted as inline comments
 * @param nitpicks        findings below the inline threshold, listed in the summary
 * @param outsideDiff     findings on lines that are not part of the reviewed diff, listed in the summary
 * @param notPostedInline actionable findings the host refused as inline comments
 * @param scope           what was reviewed, for example "all changes" or "commits abc123..def456"
 * @param filesReviewed   number of files sent to the reviewers
 * @param cost            tokens used, their cost and the model routing decision
 * @param analysis        what static analysis contributed
 * @param autoResolved    earlier bot comments that newer commits fixed (replied to, and resolved where the host allows) in this run
 */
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
        String skippedReason,
        List<Finding> nitpicks,
        List<Finding> outsideDiff,
        String scope,
        int filesReviewed,
        CostReport cost,
        int autoResolved,
        dev.reviewbot.analysis.StaticAnalysisReport analysis) {

    public ReviewOutcome {
        findings = List.copyOf(findings);
        notPostedInline = List.copyOf(notPostedInline);
        nitpicks = nitpicks == null ? List.of() : List.copyOf(nitpicks);
        outsideDiff = outsideDiff == null ? List.of() : List.copyOf(outsideDiff);
        scope = scope == null ? "" : scope;
        cost = cost == null ? CostReport.EMPTY : cost;
        analysis = analysis == null ? dev.reviewbot.analysis.StaticAnalysisReport.NONE : analysis;
    }

    public ReviewOutcome(PullRequestInfo pr, PrSummary summary, String summaryError, List<Finding> findings,
            List<Finding> notPostedInline, int droppedFindings, int ignoredFiles, int reviewErrors, Severity minSeverity,
            String reviewModels, String skippedReason, List<Finding> nitpicks, List<Finding> outsideDiff, String scope,
            int filesReviewed) {
        this(pr, summary, summaryError, findings, notPostedInline, droppedFindings, ignoredFiles, reviewErrors,
                minSeverity, reviewModels, skippedReason, nitpicks, outsideDiff, scope, filesReviewed, CostReport.EMPTY, 0, null);
    }

    public ReviewOutcome(PullRequestInfo pr, PrSummary summary, String summaryError, List<Finding> findings,
            List<Finding> notPostedInline, int droppedFindings, int ignoredFiles, int reviewErrors, Severity minSeverity,
            String reviewModels, String skippedReason) {
        this(pr, summary, summaryError, findings, notPostedInline, droppedFindings, ignoredFiles, reviewErrors,
                minSeverity, reviewModels, skippedReason, List.of(), List.of(), "", 0);
    }

    public static ReviewOutcome skipped(PullRequestInfo pr, String reason) {
        return new ReviewOutcome(pr, null, null, List.of(), List.of(), 0, 0, 0, Severity.MINOR, "", reason);
    }

    public boolean isSkipped() {
        return skippedReason != null;
    }

    public ReviewOutcome withNotPostedInline(List<Finding> notPosted) {
        return new ReviewOutcome(pr, summary, summaryError, findings, notPosted, droppedFindings, ignoredFiles,
                reviewErrors, minSeverity, reviewModels, skippedReason, nitpicks, outsideDiff, scope, filesReviewed, cost,
                autoResolved, analysis);
    }

    public ReviewOutcome withAutoResolved(int resolved) {
        return new ReviewOutcome(pr, summary, summaryError, findings, notPostedInline, droppedFindings, ignoredFiles,
                reviewErrors, minSeverity, reviewModels, skippedReason, nitpicks, outsideDiff, scope, filesReviewed, cost,
                resolved, analysis);
    }

    public ReviewOutcome withCost(CostReport report) {
        return new ReviewOutcome(pr, summary, summaryError, findings, notPostedInline, droppedFindings, ignoredFiles,
                reviewErrors, minSeverity, reviewModels, skippedReason, nitpicks, outsideDiff, scope, filesReviewed, report,
                autoResolved, analysis);
    }

    public ReviewOutcome withAnalysis(dev.reviewbot.analysis.StaticAnalysisReport report) {
        return new ReviewOutcome(pr, summary, summaryError, findings, notPostedInline, droppedFindings, ignoredFiles,
                reviewErrors, minSeverity, reviewModels, skippedReason, nitpicks, outsideDiff, scope, filesReviewed, cost,
                autoResolved, report);
    }
}
