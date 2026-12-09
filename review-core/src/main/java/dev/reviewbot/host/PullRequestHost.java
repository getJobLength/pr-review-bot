package dev.reviewbot.host;

import dev.reviewbot.review.Finding;
import dev.reviewbot.review.ReviewOutcome;
import java.util.List;
import java.util.Optional;

/**
 * Everything the review engine needs from a code host (Bitbucket, GitHub, ...). Implementations are thread-safe.
 */
public interface PullRequestHost {

    /** Short identifier, for example {@code bitbucket} or {@code github}. */
    String platform();

    PullRequestInfo getPullRequest(PrRef ref);

    /** Unified (git-style) diff of the pull request. */
    String getDiff(PrRef ref, PullRequestInfo pr);

    /** File content at a commit, or empty when the file does not exist. */
    Optional<String> getFileContent(PrRef ref, String commit, String path);

    /** All comments on the pull request: conversation comments and inline comments. */
    List<HostComment> listComments(PrRef ref);

    /** Best-effort code search in the repository; may throw when search is unavailable. */
    List<CodeSearchHit> searchCode(PrRef ref, String query, int limit);

    /** Posts a conversation comment and returns its id. */
    long createComment(PrRef ref, String markdown);

    /** Edits a conversation comment previously created by {@link #createComment}. */
    void updateComment(PrRef ref, long commentId, String markdown);

    /**
     * Posts inline comments on the new side of the diff.
     *
     * @return the comments that could not be posted (they are listed in the summary instead)
     */
    List<InlineComment> postInlineComments(PrRef ref, PullRequestInfo pr, List<InlineComment> comments);

    /** Optional platform status (for example a GitHub check run). Failures must not break the review. */
    default void publishStatus(PrRef ref, PullRequestInfo pr, ReviewOutcome outcome) {}

    record InlineComment(Finding finding, String body) {}
}
