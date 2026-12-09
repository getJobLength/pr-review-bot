package dev.reviewbot.context;

/** Rough token estimate (about four characters per token for code and English). */
public final class TokenBudget {

    public static final int CHARS_PER_TOKEN = 4;

    private TokenBudget() {}

    public static int estimate(String text) {
        return text == null ? 0 : (text.length() + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN;
    }
}
