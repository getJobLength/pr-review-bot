package dev.reviewbot.review;

import java.util.Locale;

/** What a comment asks the bot to do. */
public enum BotCommand {
    REVIEW, FULL_REVIEW, PAUSE, RESUME, SUMMARY, RESOLVE, HELP, LEARN, LEARNINGS, FORGET, CHAT, NONE;

    private static final int MAX_COMMAND_WORDS = 4;

    /**
     * Parses a comment. A comment addresses the bot when it contains {@code mention} (outside quotes and code blocks).
     * A short instruction right after the mention ("review", "full review", "pause", ...) is a command; anything else
     * is a question for the chat. The legacy {@code triggerPhrase} alone also requests a review.
     */
    public static BotCommand parse(String body, String mention, String triggerPhrase) {
        if (body == null || Markers.isBotComment(body)) {
            return NONE;
        }
        String text = visibleText(body);
        String lower = text.toLowerCase(Locale.ROOT);
        String m = mention.toLowerCase(Locale.ROOT);
        int at = indexOfMention(lower, m);
        if (at < 0) {
            boolean trigger = triggerPhrase != null && !triggerPhrase.isBlank()
                    && lower.contains(triggerPhrase.toLowerCase(Locale.ROOT));
            return trigger ? REVIEW : NONE;
        }
        String rest = lower.substring(at + m.length()).replaceFirst("^[\\s,:;.!-]+", "");
        String firstLine = rest.lines().findFirst().orElse("").strip().replaceAll("[.!?]+$", "");
        if (firstLine.isEmpty() && rest.isBlank()) {
            return HELP;
        }
        String[] words = firstLine.split("\\s+");
        if (words[0].equals("learn") || words[0].equals("learn:")) {
            return LEARN; // the rule may be long: "@reviewbot learn: we use ..."
        }
        if (words.length <= MAX_COMMAND_WORDS && rest.strip().lines().count() <= 1) {
            if (firstLine.startsWith("full review")) {
                return FULL_REVIEW;
            }
            switch (words[0]) {
                case "review", "rereview", "re-review" -> {
                    return REVIEW;
                }
                case "pause" -> {
                    return PAUSE;
                }
                case "resume" -> {
                    return RESUME;
                }
                case "summary", "summarize", "summarise" -> {
                    return SUMMARY;
                }
                case "resolve" -> {
                    return RESOLVE;
                }
                case "help" -> {
                    return HELP;
                }
                case "learnings" -> {
                    return LEARNINGS;
                }
                case "forget" -> {
                    return words.length == 2 ? FORGET : CHAT;
                }
                default -> {
                    // fall through to chat
                }
            }
        }
        return CHAT;
    }

    /** The text after {@code <mention> <word>} in the comment (original case), for example the rule of a learn command. */
    public static String argument(String body, String mention, String word) {
        String text = visibleText(body);
        int at = indexOfMention(text.toLowerCase(Locale.ROOT), mention.toLowerCase(Locale.ROOT));
        if (at < 0) {
            return "";
        }
        String rest = text.substring(at + mention.length()).replaceFirst("^[\\s,:;.!-]+", "");
        if (rest.toLowerCase(Locale.ROOT).startsWith(word)) {
            rest = rest.substring(word.length());
        }
        return rest.replaceFirst("^[\\s:,-]+", "").strip();
    }

    /** True when the text mentions the bot outside quotes and code. */
    public static boolean mentions(String body, String mention) {
        return body != null && indexOfMention(visibleText(body).toLowerCase(Locale.ROOT), mention.toLowerCase(Locale.ROOT)) >= 0;
    }

    private static int indexOfMention(String lower, String mention) {
        int from = 0;
        while (true) {
            int i = lower.indexOf(mention, from);
            if (i < 0) {
                return -1;
            }
            int end = i + mention.length();
            boolean boundary = end >= lower.length() || !Character.isLetterOrDigit(lower.charAt(end)) && lower.charAt(end) != '-';
            if (boundary) {
                return i;
            }
            from = end;
        }
    }

    /** Drops quoted lines and fenced code so that quoting a command does not run it again. */
    static String visibleText(String body) {
        StringBuilder sb = new StringBuilder();
        boolean inFence = false;
        for (String line : body.split("\r?\n")) {
            String t = line.strip();
            if (t.startsWith("```") || t.startsWith("~~~")) {
                inFence = !inFence;
                continue;
            }
            if (inFence || t.startsWith(">")) {
                continue;
            }
            sb.append(line.replaceAll("`[^`]*`", " ")).append('\n');
        }
        return sb.toString();
    }
}
