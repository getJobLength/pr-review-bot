package dev.reviewbot.review;

/**
 * The model provider refused because of the account: invalid or expired key, no permission, or no credit left. The
 * review is abandoned before anything is posted; retrying or posting a partial review would not help.
 */
public class ModelAccessException extends RuntimeException {

    public static final String MESSAGE = "AI review skipped: API key invalid or out of credit";

    public ModelAccessException(String detail, Throwable cause) {
        super(MESSAGE + " (" + detail + ")", cause);
    }
}
