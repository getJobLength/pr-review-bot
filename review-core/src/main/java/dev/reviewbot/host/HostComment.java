package dev.reviewbot.host;

/**
 * A comment on a pull request. {@code inlinePath} is null for general (conversation) comments, which is where the
 * summary lives. {@code parentId} is set for replies in a thread; {@code author} is a display name or login.
 */
public record HostComment(long id, String body, String inlinePath, Integer inlineLine, boolean deleted, Long parentId,
        String author) {

    public HostComment {
        body = body == null ? "" : body;
        author = author == null ? "" : author;
    }

    public HostComment(long id, String body, String inlinePath, Integer inlineLine, boolean deleted) {
        this(id, body, inlinePath, inlineLine, deleted, null, "");
    }

    public boolean isInline() {
        return inlinePath != null;
    }
}
