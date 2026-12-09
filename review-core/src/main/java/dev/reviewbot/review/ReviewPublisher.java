package dev.reviewbot.review;

import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Posts a review through a {@link PullRequestHost}: inline comments for new findings (skipping ones already posted on
 * earlier runs), a single summary comment that is updated in place on later runs, and an optional platform status.
 */
public class ReviewPublisher {

    private static final Logger log = LoggerFactory.getLogger(ReviewPublisher.class);

    private final CommentFormatter formatter;
    private final boolean postInline;

    public ReviewPublisher(CommentFormatter formatter, boolean postInline) {
        this.formatter = formatter;
        this.postInline = postInline;
    }

    public record Result(ReviewOutcome outcome, int inlinePosted, int inlineSkippedAsDuplicate, boolean summaryUpdated) {}

    public Result publish(PullRequestHost host, ReviewOutcome outcome, List<HostComment> existing) {
        PullRequestInfo pr = outcome.pr();
        PrRef ref = pr.ref();
        Set<String> postedFingerprints = new HashSet<>();
        for (HostComment c : existing) {
            if (!c.deleted()) {
                Markers.findingFingerprint(c.body()).ifPresent(postedFingerprints::add);
            }
        }

        List<Finding> notPosted = new ArrayList<>();
        List<PullRequestHost.InlineComment> toPost = new ArrayList<>();
        int duplicates = 0;
        for (Finding f : outcome.findings()) {
            if (!postInline) {
                notPosted.add(f);
            } else if (!postedFingerprints.add(f.fingerprint())) {
                duplicates++;
            } else {
                toPost.add(new PullRequestHost.InlineComment(f, formatter.inline(f)));
            }
        }
        int posted = 0;
        if (!toPost.isEmpty()) {
            List<PullRequestHost.InlineComment> failed;
            try {
                failed = host.postInlineComments(ref, pr, toPost);
            } catch (RuntimeException e) {
                log.warn("Posting inline comments failed for {}: {}", pr.key(), e.getMessage());
                failed = toPost;
            }
            failed.forEach(c -> notPosted.add(c.finding()));
            posted = toPost.size() - failed.size();
        }

        ReviewOutcome finalOutcome = outcome.withNotPostedInline(notPosted);
        String body = formatter.summary(finalOutcome);
        Optional<HostComment> summary = existing.stream()
                .filter(c -> !c.deleted() && c.inlinePath() == null && Markers.isSummary(c.body()))
                .reduce((first, second) -> second); // newest
        boolean updated = false;
        if (summary.isPresent()) {
            try {
                host.updateComment(ref, summary.get().id(), body);
                updated = true;
            } catch (RuntimeException e) {
                log.warn("Updating summary comment {} failed, posting a new one: {}", summary.get().id(), e.getMessage());
            }
        }
        if (!updated) {
            host.createComment(ref, body);
        }
        try {
            host.publishStatus(ref, pr, finalOutcome);
        } catch (RuntimeException e) {
            log.warn("Publishing status for {} failed: {}", pr.key(), e.getMessage());
        }
        log.info("Published {} review for {}: {} inline, {} duplicates skipped, summary {}", host.platform(), pr.key(),
                posted, duplicates, updated ? "updated" : "created");
        return new Result(finalOutcome, posted, duplicates, updated);
    }
}
