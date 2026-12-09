package dev.reviewbot.learn;

import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import java.util.List;

/** Where learnings are kept, per repository. Implementations must be safe to call from several threads. */
public interface LearningStore {

    /** All learnings of the pull request's repository, oldest first. */
    List<Learning> list(PullRequestHost host, PrRef ref);

    /** Adds a learning (with a fresh id) and returns it. */
    Learning add(PullRequestHost host, PrRef ref, Learning learning);

    /** Removes a learning by id (case-insensitive); returns whether it existed. */
    boolean remove(PullRequestHost host, PrRef ref, String id);

    /** Stores nothing (learnings disabled). */
    LearningStore NONE = new LearningStore() {
        @Override
        public List<Learning> list(PullRequestHost host, PrRef ref) {
            return List.of();
        }

        @Override
        public Learning add(PullRequestHost host, PrRef ref, Learning learning) {
            throw new IllegalStateException("Learnings are disabled (reviewbot.learnings.store: none)");
        }

        @Override
        public boolean remove(PullRequestHost host, PrRef ref, String id) {
            return false;
        }
    };
}
