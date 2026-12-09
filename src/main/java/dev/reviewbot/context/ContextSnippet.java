package dev.reviewbot.context;

/**
 * A piece of extra context for the model.
 *
 * @param priority lower is more important; snippets are added in priority order until the budget is used up
 */
public record ContextSnippet(String title, String content, int priority) {}
