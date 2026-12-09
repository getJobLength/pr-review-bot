package dev.reviewbot.host;

/**
 * A comment on a pull request. {@code inlinePath} is null for general (conversation) comments, which is where the
 * summary lives.
 */
public record HostComment(long id, String body, String inlinePath, Integer inlineLine, boolean deleted) {

    public HostComment {
        body = body == null ? "" : body;
    }
}
