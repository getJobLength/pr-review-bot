package dev.reviewbot.review;

import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Hidden markers that identify the bot's own comments and state. Two styles are supported because Markdown renderers
 * differ in how they treat raw HTML: {@code html-comment} ({@code <!-- reviewbot:... -->}) and {@code link-reference}
 * ({@code [//]: # (reviewbot:...)}). Parsing accepts both.
 *
 * <p>State lives in comments, not in a database: the summary comment records the last reviewed commit (the base for
 * incremental reviews) and whether automatic reviews are paused.
 */
public final class Markers {

    private static final Pattern SUMMARY = Pattern.compile("reviewbot:summary(?: commit=([0-9A-Za-z]+))?");
    private static final Pattern FINDING = Pattern.compile("reviewbot:finding ([0-9a-f]+)");
    private static final Pattern PAUSED = Pattern.compile("reviewbot:paused");
    private static final Pattern ANY = Pattern.compile("(?:<!--|\\[//]: #) ?\\(?reviewbot:");

    public static final String DESCRIPTION_START = "reviewbot:description-start";
    public static final String DESCRIPTION_END = "reviewbot:description-end";

    private final boolean linkReference;

    public Markers(String style) {
        this.linkReference = "link-reference".equalsIgnoreCase(style);
    }

    public String summary(String commit) {
        return wrap(commit == null || commit.isBlank() ? "reviewbot:summary" : "reviewbot:summary commit=" + commit);
    }

    public String finding(String fingerprint) {
        return wrap("reviewbot:finding " + fingerprint);
    }

    public String paused() {
        return wrap("reviewbot:paused");
    }

    /** Marks the bot's reply that closes one of its comments because the code was fixed. */
    public String resolved() {
        return wrap("reviewbot:resolved");
    }

    public static boolean isResolvedReply(String raw) {
        return raw != null && raw.contains("reviewbot:resolved");
    }

    /** Marks a chat reply or command acknowledgement, so the bot never answers itself. */
    public String reply() {
        return wrap("reviewbot:reply");
    }

    public String raw(String payload) {
        return linkReference ? "[//]: # (" + payload + ")" : "<!-- " + payload + " -->";
    }

    private String wrap(String payload) {
        return "\n\n" + raw(payload);
    }

    /** True for comments written by this bot (they carry a marker). */
    public static boolean isBotComment(String raw) {
        return raw != null && ANY.matcher(raw).find();
    }

    public static boolean isSummary(String raw) {
        return isBotComment(raw) && SUMMARY.matcher(raw).find();
    }

    public static boolean isPaused(String raw) {
        return isBotComment(raw) && PAUSED.matcher(raw).find();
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

    /** Removes every marker line (either style) from a text. */
    public static String strip(String raw) {
        return raw == null ? "" : raw.replaceAll("(?m)^\\s*(<!-- reviewbot:[^>]*-->|\\[//]: # \\(reviewbot:[^)]*\\))\\s*$\\n?", "");
    }
}
