package dev.reviewbot.llm;

/** A failed model call. {@code status} is the HTTP status, or 0 for transport/parse errors. */
public class LlmException extends RuntimeException {

    private final String provider;
    private final int status;
    private final boolean retryable;

    public LlmException(String provider, int status, boolean retryable, String message, Throwable cause) {
        super("[" + provider + "] " + message, cause);
        this.provider = provider;
        this.status = status;
        this.retryable = retryable;
    }

    public LlmException(String provider, String message) {
        this(provider, 0, false, message, null);
    }

    public String provider() {
        return provider;
    }

    public int status() {
        return status;
    }

    public boolean retryable() {
        return retryable;
    }

    /** 408, 409, 429, 5xx and Anthropic's 529 "overloaded" are worth retrying. */
    public static boolean isRetryableStatus(int status) {
        return status == 408 || status == 409 || status == 429 || status >= 500;
    }
}
