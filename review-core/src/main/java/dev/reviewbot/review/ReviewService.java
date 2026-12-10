package dev.reviewbot.review;

import dev.reviewbot.host.HostRegistry;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.review.ConversationService.CommentEvent;
import dev.reviewbot.review.ReviewEngine.Mode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs reviews and comment commands asynchronously for webhook handlers of any platform. At most one review per pull
 * request runs at a time; a request arriving meanwhile is remembered and runs once the current one finishes.
 */
public class ReviewService {

    private static final Logger log = LoggerFactory.getLogger(ReviewService.class);
    private static final int REMEMBERED_COMMITS = 2000;

    private final ReviewEngine engine;
    private final HostRegistry hosts;
    private final ExecutorService executor;
    private final ConversationService conversation;
    private final String mention;
    private final String triggerPhrase;
    private final Map<String, ReviewRequest> pending = new ConcurrentHashMap<>();
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final Set<String> reviewedCommits = Collections.synchronizedSet(Collections.newSetFromMap(
            new LinkedHashMap<>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > REMEMBERED_COMMITS;
                }
            }));

    public ReviewService(ReviewEngine engine, HostRegistry hosts, ExecutorService executor,
            ConversationService conversation, String mention, String triggerPhrase) {
        this.engine = engine;
        this.hosts = hosts;
        this.executor = executor;
        this.conversation = conversation;
        this.mention = mention == null || mention.isBlank() ? "@reviewbot" : mention;
        this.triggerPhrase = triggerPhrase;
    }

    public ReviewService(ReviewEngine engine, HostRegistry hosts, ExecutorService executor) {
        this(engine, hosts, executor, null, "@reviewbot", "@reviewbot review");
    }

    /**
     * @param sourceCommit head commit from the event, if known (used for "already reviewed" checks)
     * @param mode         {@link Mode#AUTO} for pushes, {@link Mode#REVIEW} / {@link Mode#FULL} for requests
     */
    public record ReviewRequest(String platform, PrRef ref, String sourceCommit, Mode mode, String reason) {

        public ReviewRequest(String platform, PrRef ref, String sourceCommit, boolean force, String reason) {
            this(platform, ref, sourceCommit, force ? Mode.REVIEW : Mode.AUTO, reason);
        }

        public boolean force() {
            return mode != Mode.AUTO;
        }

        String key() {
            return platform + ":" + ref.key();
        }
    }

    /** The outcome of handling a webhook event, returned to the caller as JSON. */
    public record Decision(boolean accepted, String reason) {

        public static Decision ignored(String reason) {
            return new Decision(false, reason);
        }
    }

    /** True when this exact commit of the pull request was reviewed by this instance. */
    public boolean alreadyReviewed(String platform, PrRef ref, String commit) {
        return commit != null && !commit.isEmpty() && reviewedCommits.contains(commitKey(platform, ref, commit));
    }

    public Decision submit(ReviewRequest request) {
        String key = request.key();
        if (!running.add(key)) {
            pending.merge(key, request, (old, neu) -> neu.mode().ordinal() >= old.mode().ordinal() ? neu : old);
            log.info("Review of {} already running; queued {} for afterwards", key, request.reason());
            return new Decision(true, "queued after the running review");
        }
        executor.execute(() -> runLoop(request));
        return new Decision(true, "review scheduled");
    }

    /**
     * Handles a new comment: review commands are queued like reviews; questions and other commands are answered in
     * the background. Comments written by the bot must be filtered out by the caller (or carry a bot marker).
     */
    public Decision handleComment(CommentEvent event) {
        BotCommand command = BotCommand.parse(event.body(), mention, triggerPhrase);
        switch (command) {
            case REVIEW, FULL_REVIEW -> {
                Mode mode = command == BotCommand.FULL_REVIEW ? Mode.FULL : Mode.REVIEW;
                return submit(new ReviewRequest(event.platform(), event.ref(), "", mode,
                        command == BotCommand.FULL_REVIEW ? "full review requested" : "review requested"));
            }
            case NONE -> {
                if (conversation == null || event.parentId() == null) {
                    return Decision.ignored("comment does not mention the bot");
                }
            }
            default -> {
                if (conversation == null) {
                    return Decision.ignored("comment commands are not enabled");
                }
            }
        }
        executor.execute(() -> {
            try {
                conversation.handle(hosts.get(event.platform()), event, command);
            } catch (RuntimeException e) {
                log.error("Handling {} for comment {} on {} failed: {}", command, event.commentId(), event.ref().key(),
                        e.getMessage(), e);
            }
        });
        return new Decision(true, command == BotCommand.NONE ? "reply in a thread; answering if it is the bot's"
                : command.name().toLowerCase(Locale.ROOT).replace('_', ' ') + " scheduled");
    }

    private void runLoop(ReviewRequest first) {
        String key = first.key();
        ReviewRequest request = first;
        while (true) {
            runOne(request);
            request = pending.remove(key);
            if (request != null) {
                continue;
            }
            running.remove(key);
            // submit() may have queued a request between pending.remove() and running.remove().
            if (pending.containsKey(key) && running.add(key)) {
                request = pending.remove(key);
                if (request != null) {
                    continue;
                }
                running.remove(key);
            }
            return;
        }
    }

    private void runOne(ReviewRequest request) {
        try {
            ReviewOutcome outcome = engine.run(hosts.get(request.platform()), request.ref(),
                    new ReviewEngine.Options(request.mode(), false));
            if (outcome == null) {
                return;
            }
            if (outcome.reviewErrors() == 0) {
                reviewedCommits.add(commitKey(request.platform(), request.ref(), outcome.pr().sourceCommit()));
            }
            if (outcome.isSkipped()) {
                log.info("Review of {} skipped: {}", request.key(), outcome.skippedReason());
            } else {
                log.info("Review of {} done ({}): {} findings", request.key(), request.reason(), outcome.findings().size());
            }
        } catch (ModelAccessException e) {
            log.warn("{} on {}", e.getMessage(), request.key());
            try {
                var host = hosts.get(request.platform());
                host.publishSkipped(request.ref(), host.getPullRequest(request.ref()), ModelAccessException.MESSAGE,
                        "The model provider refused the request (invalid or expired API key, or no credit left), so "
                                + "nothing was posted.");
            } catch (RuntimeException ignored) {
                // best effort
            }
        } catch (RuntimeException e) {
            log.error("Review of {} failed: {}", request.key(), e.getMessage(), e);
        }
    }

    /** Commit hashes are compared on their first 12 characters (Bitbucket sends abbreviated hashes). */
    private static String commitKey(String platform, PrRef ref, String commit) {
        String c = commit.length() > 12 ? commit.substring(0, 12) : commit;
        return platform + ":" + ref.key() + "@" + c.toLowerCase(Locale.ROOT);
    }

    /** Shared trigger check for comment events: contains the phrase and was not written by the bot. */
    public static boolean isTriggerComment(String body, String triggerPhrase) {
        if (body == null || Markers.isBotComment(body)) {
            return false;
        }
        return body.toLowerCase(Locale.ROOT).contains(triggerPhrase.toLowerCase(Locale.ROOT));
    }
}
