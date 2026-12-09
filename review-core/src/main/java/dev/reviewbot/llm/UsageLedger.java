package dev.reviewbot.llm;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Collects the token usage of every model call made while a review (or chat answer) runs.
 *
 * <p>The ledger is bound to the current thread with {@link #open()} and is inherited by threads started from it. The
 * review executor starts a new (virtual) thread per task, so batch, summary and ensemble calls all report into the
 * ledger of the review that started them. Providers call {@link #record} after each successful response; without an
 * open ledger the call is a no-op.
 */
public final class UsageLedger implements AutoCloseable {

    private static final InheritableThreadLocal<UsageLedger> CURRENT = new InheritableThreadLocal<>();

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

    /** Records one model call into the ledger of the current thread, if any. */
    public static void record(String provider, String model, long inputTokens, long outputTokens) {
        UsageLedger ledger = CURRENT.get();
        if (ledger != null && (inputTokens > 0 || outputTokens > 0)) {
            ledger.entries.add(new TokenUsage(provider, model, inputTokens, outputTokens));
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
