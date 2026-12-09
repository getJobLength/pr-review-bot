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
        // Retrying cannot fix a bad key or an empty account (OpenAI reports "insufficient_quota" as a 429).
        this.retryable = retryable && !isAccessProblem(status, message);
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

    /**
     * Whether the provider refused because of the account rather than the request: an invalid, expired or revoked
     * key (401), no permission (403), or no credit or quota left.
     */
    public static boolean isAccessProblem(int status, String message) {
        if (status == 401 || status == 402 || status == 403) {
            return true;
        }
        String m = message == null ? "" : message.toLowerCase(java.util.Locale.ROOT);
        return m.contains("credit balance") || m.contains("billing") || m.contains("insufficient_quota")
                || m.contains("exceeded your current quota") || m.contains("invalid x-api-key")
                || m.contains("authentication_error") || m.contains("permission_error");
    }

    /** True if {@code error}, a cause or a suppressed exception is an {@link #isAccessProblem access problem}. */
    public static boolean isAccessProblem(Throwable error) {
        java.util.Deque<Throwable> todo = new java.util.ArrayDeque<>();
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        if (error != null) {
            todo.add(error);
        }
        while (!todo.isEmpty()) {
            Throwable t = todo.poll();
            if (!seen.add(t)) {
                continue;
            }
            int status = t instanceof LlmException e ? e.status() : 0;
            if (isAccessProblem(status, t.getMessage())) {
                return true;
            }
            if (t.getCause() != null) {
                todo.add(t.getCause());
            }
            todo.addAll(java.util.List.of(t.getSuppressed()));
        }
        return false;
    }

    /** 408, 409, 429, 5xx and Anthropic's 529 "overloaded" are worth retrying. */
    public static boolean isRetryableStatus(int status) {
        return status == 408 || status == 409 || status == 429 || status >= 500;
    }
}
