package dev.reviewbot.host;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

/** In-memory {@link PullRequestHost} for tests: holds one pull request, its diffs, files and comments. */
public class FakeHost implements PullRequestHost {

    public PullRequestInfo pr;
    public String diff = "";
    public final Map<String, String> incrementalDiffs = new HashMap<>();
    public final Map<String, String> files = new HashMap<>();
    public final List<HostComment> comments = new CopyOnWriteArrayList<>();
    public final List<InlineComment> inlinePosted = new CopyOnWriteArrayList<>();
    public final List<String> replies = new CopyOnWriteArrayList<>();
    public final List<Long> replyTargets = new CopyOnWriteArrayList<>();
    public final List<String> descriptions = new CopyOnWriteArrayList<>();
    public final List<String> incrementalRequests = new CopyOnWriteArrayList<>();
    public int resolved;
    public boolean rich = true;
    private final AtomicLong ids = new AtomicLong(1000);

    public FakeHost(PullRequestInfo pr) {
        this.pr = pr;
    }

    @Override
    public String platform() {
        return "fake";
    }

    @Override
    public PullRequestInfo getPullRequest(PrRef ref) {
        return pr;
    }

    @Override
    public String getDiff(PrRef ref, PullRequestInfo pr) {
        return diff;
    }

    @Override
    public Optional<String> getIncrementalDiff(PrRef ref, String fromCommit, String toCommit) {
        incrementalRequests.add(fromCommit + ".." + toCommit);
        return Optional.ofNullable(incrementalDiffs.get(fromCommit + ".." + toCommit));
    }

    @Override
    public Optional<String> getFileContent(PrRef ref, String commit, String path) {
        return Optional.ofNullable(files.get(commit + ":" + path));
    }

    @Override
    public List<HostComment> listComments(PrRef ref) {
        return new ArrayList<>(comments);
    }

    @Override
    public List<CodeSearchHit> searchCode(PrRef ref, String query, int limit) {
        return List.of();
    }

    @Override
    public long createComment(PrRef ref, String markdown) {
        long id = ids.incrementAndGet();
        comments.add(new HostComment(id, markdown, null, null, false, null, "bot"));
        return id;
    }

    @Override
    public void updateComment(PrRef ref, long commentId, String markdown) {
        for (int i = 0; i < comments.size(); i++) {
            HostComment c = comments.get(i);
            if (c.id() == commentId) {
                comments.set(i, new HostComment(c.id(), markdown, c.inlinePath(), c.inlineLine(), false, c.parentId(), c.author()));
                return;
            }
        }
        throw new IllegalArgumentException("No comment " + commentId);
    }

    @Override
    public long replyToComment(PrRef ref, HostComment threadRoot, String markdown) {
        replies.add(markdown);
        replyTargets.add(threadRoot.id());
        long id = ids.incrementAndGet();
        comments.add(new HostComment(id, markdown, threadRoot.inlinePath(), threadRoot.inlineLine(), false,
                threadRoot.id(), "bot"));
        return id;
    }

    @Override
    public List<InlineComment> postInlineComments(PrRef ref, PullRequestInfo pr, List<InlineComment> list) {
        for (InlineComment c : list) {
            inlinePosted.add(c);
            comments.add(new HostComment(ids.incrementAndGet(), c.body(), c.finding().path(), c.finding().line(), false,
                    null, "bot"));
        }
        return List.of();
    }

    @Override
    public boolean updateDescription(PrRef ref, PullRequestInfo info, String description) {
        descriptions.add(description);
        pr = new PullRequestInfo(info.owner(), info.repo(), info.number(), info.title(), description, info.author(),
                info.state(), info.draft(), info.sourceBranch(), info.sourceCommit(), info.destinationBranch(),
                info.destinationCommit());
        return true;
    }

    @Override
    public int resolveBotComments(PrRef ref) {
        return resolved;
    }

    /** Root comment ids of threads resolved through {@link #resolveThread} (or marked resolved by a person). */
    public final java.util.Set<Long> resolvedThreads = new java.util.LinkedHashSet<>();

    @Override
    public java.util.Set<Long> resolvedThreadRoots(PrRef ref) {
        return java.util.Set.copyOf(resolvedThreads);
    }

    @Override
    public boolean resolveThread(PrRef ref, HostComment root) {
        return resolvedThreads.add(root.id());
    }

    @Override
    public boolean supportsRichMarkdown() {
        return rich;
    }

    /** Adds a comment written by a person and returns it. */
    public HostComment addUserComment(String body, String path, Integer line, Long parentId) {
        HostComment c = new HostComment(ids.incrementAndGet(), body, path, line, false, parentId, "dana");
        comments.add(c);
        return c;
    }

    /** Repository notes by key (on GitHub: issues). */
    public final java.util.Map<String, String> notes = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public java.util.Optional<String> readRepoNote(PrRef ref, String key) {
        return java.util.Optional.ofNullable(notes.get(key));
    }

    @Override
    public boolean writeRepoNote(PrRef ref, String key, String title, String markdown) {
        notes.put(key, "# " + title + "\n\n" + markdown);
        return true;
    }

    /** The current summary comment body, or null. */
    public String summaryBody() {
        return comments.stream().filter(c -> c.body().contains("reviewbot:summary")).reduce((a, b) -> b)
                .map(HostComment::body).orElse(null);
    }

    /** Simulates a push: a new head commit. */
    public void push(String newHead) {
        pr = new PullRequestInfo(pr.owner(), pr.repo(), pr.number(), pr.title(), pr.description(), pr.author(),
                pr.state(), pr.draft(), pr.sourceBranch(), newHead, pr.destinationBranch(), pr.destinationCommit());
    }
}
