package dev.reviewbot.review;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hidden markers that identify the bot's own comments. Two styles are supported because Markdown renderers differ in
 * how they treat raw HTML: {@code html-comment} ({@code <!-- reviewbot:... -->}) and {@code link-reference}
 * ({@code [//]: # (reviewbot:...)}). Parsing accepts both.
 */
public final class Markers {

    private static final Pattern SUMMARY = Pattern.compile("reviewbot:summary(?: commit=([0-9A-Za-z]+))?");
    private static final Pattern FINDING = Pattern.compile("reviewbot:finding ([0-9a-f]+)");
    private static final Pattern ANY = Pattern.compile("(?:<!--|\\[//]: #) ?\\(?reviewbot:");

    private final boolean linkReference;

    public Markers(String style) {
        this.linkReference = "link-reference".equalsIgnoreCase(style);
    }

    public String summary(String commit) {
        return wrap("reviewbot:summary commit=" + commit);
    }

    public String finding(String fingerprint) {
        return wrap("reviewbot:finding " + fingerprint);
    }

    private String wrap(String payload) {
        return linkReference ? "\n\n[//]: # (" + payload + ")" : "\n\n<!-- " + payload + " -->";
    }

    /** True for comments written by this bot (they carry a marker). */
    public static boolean isBotComment(String raw) {
        return raw != null && ANY.matcher(raw).find();
    }

    public static boolean isSummary(String raw) {
        return isBotComment(raw) && SUMMARY.matcher(raw).find();
    }

    public static Optional<String> summaryCommit(String raw) {
        if (!isBotComment(raw)) {
            return Optional.empty();
        }
        Matcher m = SUMMARY.matcher(raw);
        return m.find() ? Optional.ofNullable(m.group(1)) : Optional.empty();
    }

    public static Optional<String> findingFingerprint(String raw) {
        if (!isBotComment(raw)) {
            return Optional.empty();
        }
        Matcher m = FINDING.matcher(raw);
        return m.find() ? Optional.of(m.group(1)) : Optional.empty();
    }
}
