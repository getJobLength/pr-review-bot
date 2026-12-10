package dev.reviewbot.learn;

import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps learnings on the code host itself, in a document people can read and edit (on GitHub: an issue titled
 * "Review bot learnings"). Needs no storage of its own, which suits GitHub Actions where the runner's disk is
 * discarded after each job.
 */
public class HostLearningStore implements LearningStore {

    public static final String NOTE = "learnings";
    static final String HEADER = """
            Team preferences the review bot learned from review discussions. They are added to its review instructions \
            for this repository.

            Remove one by commenting `@reviewbot forget <id>` on any pull request, or edit this list (one per line).

            """;

    @Override
    public synchronized List<Learning> list(PullRequestHost host, PrRef ref) {
        return LearningsMarkdown.parse(host.readRepoNote(ref, NOTE).orElse(""));
    }

    @Override
    public synchronized Learning add(PullRequestHost host, PrRef ref, Learning learning) {
        Learning stored = new Learning(Learning.newId(), learning.text(), learning.path(), learning.author(), learning.source());
        List<Learning> all = new ArrayList<>(list(host, ref));
        all.add(stored);
        save(host, ref, all);
        return stored;
    }

    @Override
    public synchronized boolean remove(PullRequestHost host, PrRef ref, String id) {
        List<Learning> all = new ArrayList<>(list(host, ref));
        boolean removed = all.removeIf(l -> l.id().equalsIgnoreCase(id));
        if (removed) {
            save(host, ref, all);
        }
        return removed;
    }

    private void save(PullRequestHost host, PrRef ref, List<Learning> all) {
        if (!host.writeRepoNote(ref, NOTE, "Review bot learnings", HEADER + LearningsMarkdown.render(all))) {
            throw new IllegalStateException(host.platform() + " cannot store learnings; use reviewbot.learnings.store: file");
        }
    }

}
