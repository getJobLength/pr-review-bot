package dev.reviewbot.learn;

import java.util.Locale;
import java.util.UUID;

/**
 * A team preference the bot learned from a review discussion, for example "we use constructor injection, don't flag
 * field injection in tests". Applied to later reviews of the same repository.
 *
 * @param id     short id people use to remove it ({@code @reviewbot forget <id>})
 * @param text   the rule, one or two sentences
 * @param path   optional glob the rule is limited to (null: the whole repository)
 * @param author who taught it
 * @param source where it came from, for example "PR #12"
 */
public record Learning(String id, String text, String path, String author, String source) {

    public static final int MAX_TEXT = 500;

    public Learning {
        text = text == null ? "" : text.strip().replaceAll("\\s*\\R\\s*", " ");
        if (text.length() > MAX_TEXT) {
            text = text.substring(0, MAX_TEXT);
        }
        path = path == null || path.isBlank() ? null : path.strip();
        author = author == null ? "" : author.strip();
        source = source == null ? "" : source.strip();
    }

    public static String newId() {
        return "L" + UUID.randomUUID().toString().replace("-", "").substring(0, 6).toLowerCase(Locale.ROOT);
    }
}
