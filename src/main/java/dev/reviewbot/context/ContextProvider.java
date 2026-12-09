package dev.reviewbot.context;

import dev.reviewbot.diff.FileDiff;
import java.util.List;

/**
 * Supplies codebase context for one review batch. Implementations must be best-effort: failures are logged by the
 * assembler and never break a review.
 *
 * <p>This is the extension point for a Greptile-style retriever (embeddings / code-graph index): implement it, give
 * its snippets a priority between the changed-file contents and the code-search hits, and register it as a bean.
 */
public interface ContextProvider {

    String name();

    List<ContextSnippet> provide(ReviewContext context, List<FileDiff> batch);
}
