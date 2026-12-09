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
 * earlier runs), a single summary comment that is updated in place on later runs, the high-level summary in the PR
 * description, and an optional platform status.
 */
public class ReviewPublisher {

    private static final Logger log = LoggerFactory.getLogger(ReviewPublisher.class);

    private final CommentFormatter formatter;
    private final boolean postInline;
    private final boolean updateDescription;

    public ReviewPublisher(CommentFormatter formatter, boolean postInline, boolean updateDescription) {
        this.formatter = formatter;
        this.postInline = postInline;
        this.updateDescription = updateDescription;
    }

    public ReviewPublisher(CommentFormatter formatter, boolean postInline) {
        this(formatter, postInline, false);
    }

    public record Result(ReviewOutcome outcome, int inlinePosted, int inlineSkippedAsDuplicate, boolean summaryUpdated) {}

    public Result publish(PullRequestHost host, ReviewOutcome outcome, List<HostComment> existing) {
        PullRequestInfo pr = outcome.pr();
        PrRef ref = pr.ref();
        boolean rich = host.supportsRichMarkdown();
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
                toPost.add(new PullRequestHost.InlineComment(f, formatter.inline(f, rich)));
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
        Optional<HostComment> summary = latestSummary(existing);
        boolean paused = summary.map(c -> Markers.isPaused(c.body())).orElse(false);
        String body = formatter.summary(finalOutcome, rich, paused);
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
        if (updateDescription) {
            publishDescription(host, pr, finalOutcome.summary());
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

    /** Writes the high-level summary into the PR description; returns true when the description changed. */
    public boolean publishDescription(PullRequestHost host, PullRequestInfo pr, PrSummary summary) {
        if (summary == null || summary.highlights().isEmpty()) {
            return false;
        }
        String updated = formatter.applyDescription(pr.description(), formatter.descriptionSection(summary));
        if (updated.equals(pr.description())) {
            return false;
        }
        try {
            return host.updateDescription(pr.ref(), pr, updated);
        } catch (RuntimeException e) {
            log.warn("Updating the description of {} failed: {}", pr.key(), e.getMessage());
            return false;
        }
    }

    public static Optional<HostComment> latestSummary(List<HostComment> comments) {
        return comments.stream()
                .filter(c -> !c.deleted() && c.inlinePath() == null && Markers.isSummary(c.body()))
                .reduce((first, second) -> second);
    }
}
