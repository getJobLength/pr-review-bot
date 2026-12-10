package dev.reviewbot.host;

import dev.reviewbot.review.Finding;
import dev.reviewbot.review.ReviewOutcome;
import java.util.List;
import java.util.Optional;

/**
 * Everything the review engine needs from a code host (Bitbucket, GitHub, ...). Implementations are thread-safe.
 * Methods with a default implementation are optional capabilities.
 */
public interface PullRequestHost {

    /** Short identifier, for example {@code bitbucket} or {@code github}. */
    String platform();

    PullRequestInfo getPullRequest(PrRef ref);

    /** Unified (git-style) diff of the pull request. */
    String getDiff(PrRef ref, PullRequestInfo pr);

    /**
     * Unified diff of the changes from {@code fromCommit} to {@code toCommit} (used for incremental reviews of new
     * pushes). Empty when the host cannot produce it, for example after a force push.
     */
    default Optional<String> getIncrementalDiff(PrRef ref, String fromCommit, String toCommit) {
        return Optional.empty();
    }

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
     * Replies to a comment: in the same thread for inline comments, as a new conversation comment otherwise.
     * {@code threadRoot} is the first comment of the thread.
     */
    default long replyToComment(PrRef ref, HostComment threadRoot, String markdown) {
        return createComment(ref, markdown);
    }

    /**
     * Posts inline comments on the new side of the diff.
     *
     * @return the comments that could not be posted (they are listed in the summary instead)
     */
    List<InlineComment> postInlineComments(PrRef ref, PullRequestInfo pr, List<InlineComment> comments);

    /** Replaces the pull request description. Returns false when the host does not support it. */
    default boolean updateDescription(PrRef ref, PullRequestInfo pr, String description) {
        return false;
    }

    /**
     * Reads a repository-wide note the bot keeps on the host (for example its learnings), or empty if there is none or
     * the host does not support notes.
     */
    default java.util.Optional<String> readRepoNote(PrRef ref, String key) {
        return java.util.Optional.empty();
    }

    /** Creates or replaces a repository-wide note. Returns false when the host does not support notes. */
    default boolean writeRepoNote(PrRef ref, String key, String title, String markdown) {
        return false;
    }

    /** Ids of the root comments of review threads that are already resolved (optional; empty if unknown). */
    default java.util.Set<Long> resolvedThreadRoots(PrRef ref) {
        return java.util.Set.of();
    }

    /** Marks the thread that starts with {@code root} as resolved. Returns false if the host cannot. */
    default boolean resolveThread(PrRef ref, HostComment root) {
        return false;
    }

    /** Marks the bot's open inline comment threads as resolved; returns how many were resolved. */

    default int resolveBotComments(PrRef ref) {
        return 0;
    }

    /**
     * Optional neutral platform status with a message, for a review that was skipped (for example because the model
     * provider refused the API key). Failures must not break anything.
     */
    default void publishSkipped(PrRef ref, PullRequestInfo pr, String title, String text) {}

    /** Optional platform status (for example a GitHub check run). Failures must not break the review. */
    default void publishStatus(PrRef ref, PullRequestInfo pr, ReviewOutcome outcome) {}

    /** Whether comments may use HTML such as {@code <details>} and Mermaid diagrams. */
    default boolean supportsRichMarkdown() {
        return false;
    }

    record InlineComment(Finding finding, String body) {}
}
