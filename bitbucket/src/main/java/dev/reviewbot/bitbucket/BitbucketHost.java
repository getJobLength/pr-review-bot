package dev.reviewbot.bitbucket;

import dev.reviewbot.host.CodeSearchHit;
import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.review.Markers;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@link PullRequestHost} for Bitbucket Cloud. Inline comments are posted one by one (Bitbucket has no batch API). */
public class BitbucketHost implements PullRequestHost {

    public static final String PLATFORM = "bitbucket";
    private static final Logger log = LoggerFactory.getLogger(BitbucketHost.class);

    private final BitbucketClient client;

    public BitbucketHost(BitbucketClient client) {
        this.client = client;
    }

    @Override
    public String platform() {
        return PLATFORM;
    }

    @Override
    public PullRequestInfo getPullRequest(PrRef ref) {
        return client.getPullRequest(ref.owner(), ref.repo(), ref.number());
    }

    @Override
    public String getDiff(PrRef ref, PullRequestInfo pr) {
        return client.getDiff(ref.owner(), ref.repo(), ref.number());
    }

    @Override
    public Optional<String> getFileContent(PrRef ref, String commit, String path) {
        return client.getFileContent(ref.owner(), ref.repo(), commit, path);
    }

    @Override
    public List<HostComment> listComments(PrRef ref) {
        return client.listComments(ref.owner(), ref.repo(), ref.number());
    }

    @Override
    public List<CodeSearchHit> searchCode(PrRef ref, String query, int limit) {
        return client.searchCode(ref.owner(), ref.repo(), query, limit);
    }

    @Override
    public long createComment(PrRef ref, String markdown) {
        return client.createComment(ref.owner(), ref.repo(), ref.number(), markdown);
    }

    @Override
    public void updateComment(PrRef ref, long commentId, String markdown) {
        client.updateComment(ref.owner(), ref.repo(), ref.number(), commentId, markdown);
    }

    @Override
    public long replyToComment(PrRef ref, HostComment threadRoot, String markdown) {
        return client.createReply(ref.owner(), ref.repo(), ref.number(), threadRoot.id(), markdown);
    }

    @Override
    public Optional<String> getIncrementalDiff(PrRef ref, String fromCommit, String toCommit) {
        return client.getCommitRangeDiff(ref.owner(), ref.repo(), fromCommit, toCommit);
    }

    @Override
    public boolean updateDescription(PrRef ref, PullRequestInfo pr, String description) {
        client.updateDescription(ref.owner(), ref.repo(), ref.number(), pr.title(), description);
        return true;
    }

    /** Resolves one comment thread (Bitbucket's comment resolve endpoint). */
    @Override
    public boolean resolveThread(PrRef ref, HostComment root) {
        if (root.parentId() != null) {
            return false; // only a thread's top-level comment can be resolved
        }
        try {
            client.resolveComment(ref.owner(), ref.repo(), ref.number(), root.id());
            return true;
        } catch (RuntimeException e) {
            log.debug("Resolving comment {} on {} failed: {}", root.id(), ref, e.getMessage());
            return false;
        }
    }

    /** Resolves the bot's top-level inline finding comments. */
    @Override
    public int resolveBotComments(PrRef ref) {
        int resolved = 0;
        for (HostComment c : listComments(ref)) {
            if (c.deleted() || !c.isInline() || c.parentId() != null || Markers.findingFingerprint(c.body()).isEmpty()) {
                continue;
            }
            try {
                client.resolveComment(ref.owner(), ref.repo(), ref.number(), c.id());
                resolved++;
            } catch (RuntimeException e) {
                log.debug("Resolving comment {} on {} failed (maybe already resolved): {}", c.id(), ref, e.getMessage());
            }
        }
        return resolved;
    }

    @Override
    public List<InlineComment> postInlineComments(PrRef ref, PullRequestInfo pr, List<InlineComment> comments) {
        List<InlineComment> failed = new ArrayList<>();
        for (InlineComment c : comments) {
            try {
                client.createInlineComment(ref.owner(), ref.repo(), ref.number(), c.finding().path(), c.finding().line(), c.body());
            } catch (RuntimeException e) {
                log.warn("Inline comment on {}:{} failed for {}: {}", c.finding().path(), c.finding().line(), ref, e.getMessage());
                failed.add(c);
            }
        }
        return failed;
    }
}
