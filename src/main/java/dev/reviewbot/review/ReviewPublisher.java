package dev.reviewbot.review;

import dev.reviewbot.bitbucket.BitbucketClient;
import dev.reviewbot.bitbucket.PrComment;
import dev.reviewbot.bitbucket.PullRequestInfo;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Posts a review to Bitbucket: inline comments for new findings (skipping ones already posted on earlier runs) and a
 * single summary comment that is updated in place on later runs.
 */
public class ReviewPublisher {

    private static final Logger log = LoggerFactory.getLogger(ReviewPublisher.class);

    private final BitbucketClient bitbucket;
    private final CommentFormatter formatter;
    private final boolean postInline;

    public ReviewPublisher(BitbucketClient bitbucket, CommentFormatter formatter, boolean postInline) {
        this.bitbucket = bitbucket;
        this.formatter = formatter;
        this.postInline = postInline;
    }

    public record Result(ReviewOutcome outcome, int inlinePosted, int inlineSkippedAsDuplicate, boolean summaryUpdated) {}

    public Result publish(ReviewOutcome outcome, List<PrComment> existing) {
        PullRequestInfo pr = outcome.pr();
        Set<String> postedFingerprints = new HashSet<>();
        for (PrComment c : existing) {
            if (!c.deleted()) {
                Markers.findingFingerprint(c.raw()).ifPresent(postedFingerprints::add);
            }
        }

        List<Finding> notPosted = new ArrayList<>();
        int posted = 0;
        int duplicates = 0;
        for (Finding f : outcome.findings()) {
            if (!postInline) {
                notPosted.add(f);
                continue;
            }
            if (!postedFingerprints.add(f.fingerprint())) {
                duplicates++;
                continue;
            }
            try {
                bitbucket.createInlineComment(pr.workspace(), pr.repoSlug(), pr.id(), f.path(), f.line(), formatter.inline(f));
                posted++;
            } catch (RuntimeException e) {
                log.warn("Inline comment on {}:{} failed for {}: {}", f.path(), f.line(), pr.key(), e.getMessage());
                notPosted.add(f);
            }
        }

        ReviewOutcome finalOutcome = outcome.withNotPostedInline(notPosted);
        String body = formatter.summary(finalOutcome);
        Optional<PrComment> summary = existing.stream()
                .filter(c -> !c.deleted() && c.inlinePath() == null && Markers.isSummary(c.raw()))
                .reduce((first, second) -> second); // newest
        boolean updated = false;
        if (summary.isPresent()) {
            try {
                bitbucket.updateComment(pr.workspace(), pr.repoSlug(), pr.id(), summary.get().id(), body);
                updated = true;
            } catch (RuntimeException e) {
                log.warn("Updating summary comment {} failed, posting a new one: {}", summary.get().id(), e.getMessage());
            }
        }
        if (!updated) {
            bitbucket.createComment(pr.workspace(), pr.repoSlug(), pr.id(), body);
        }
        log.info("Published review for {}: {} inline, {} duplicates skipped, summary {}", pr.key(), posted, duplicates,
                updated ? "updated" : "created");
        return new Result(finalOutcome, posted, duplicates, updated);
    }
}
