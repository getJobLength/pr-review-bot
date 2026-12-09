package dev.reviewbot.llm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Collects the token usage of every model call made while a review (or chat answer) runs.
 *
 * <p>The ledger is bound to the current thread with {@link #open()}. Work handed to an executor must be wrapped with
 * {@link #propagate} so that it reports into the ledger of the review that submitted it, whatever thread (pooled or
 * not) runs it. Providers call {@link #record} after each successful response; without a ledger the call is a no-op.
 */
public final class UsageLedger implements AutoCloseable {

    private static final ThreadLocal<UsageLedger> CURRENT = new ThreadLocal<>();

    private final List<TokenUsage> entries = Collections.synchronizedList(new ArrayList<>());
    private final UsageLedger previous;

    private UsageLedger(UsageLedger previous) {
        this.previous = previous;
    }

    /** Starts collecting for the current thread (and threads it starts). Close it to stop. */
    public static UsageLedger open() {
        UsageLedger ledger = new UsageLedger(CURRENT.get());
        CURRENT.set(ledger);
        return ledger;
    }

    /** Wraps a task so that it runs with the ledger that is current now (at submit time), then restores the thread. */
    public static <T> java.util.function.Supplier<T> propagate(java.util.function.Supplier<T> task) {
        UsageLedger captured = CURRENT.get();
        return () -> {
            UsageLedger before = CURRENT.get();
            CURRENT.set(captured);
            try {
                return task.get();
            } finally {
                if (before == null) {
                    CURRENT.remove();
                } else {
                    CURRENT.set(before);
                }
            }
        };
    }

    /** Records one model call into the ledger of the current thread, if any. */
    public static void record(String provider, String model, long inputTokens, long outputTokens) {
        record(new TokenUsage(provider, model, inputTokens, outputTokens));
    }

    /** Records one model call, with its prompt-cache counts, into the ledger of the current thread, if any. */
    public static void record(TokenUsage usage) {
        UsageLedger ledger = CURRENT.get();
        if (ledger != null && (usage.inputTokens() > 0 || usage.outputTokens() > 0)) {
            ledger.entries.add(usage);
        }
    }

    public List<TokenUsage> entries() {
        synchronized (entries) {
            return List.copyOf(entries);
        }
    }

    @Override
    public void close() {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
