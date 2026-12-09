package dev.reviewbot.bitbucket;

/** A failed Bitbucket API call. {@code status} is 0 for transport errors. */
public class BitbucketException extends RuntimeException {

    private final int status;

    public BitbucketException(int status, String message) {
        super(message);
        this.status = status;
    }

    public BitbucketException(String message, Throwable cause) {
        super(message, cause);
        this.status = 0;
    }

    public int status() {
        return status;
    }
}
