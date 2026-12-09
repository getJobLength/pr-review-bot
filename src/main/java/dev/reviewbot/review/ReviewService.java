package dev.reviewbot.review;

import com.fasterxml.jackson.databind.JsonNode;
import dev.reviewbot.config.ReviewBotProperties;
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
 * Turns webhook events into asynchronous review runs. At most one review per pull request runs at a time; a request
 * arriving meanwhile is remembered and runs once the current one finishes.
 */
public class ReviewService {

    private static final Logger log = LoggerFactory.getLogger(ReviewService.class);
    private static final int REMEMBERED_COMMITS = 2000;

    private final ReviewEngine engine;
    private final ReviewBotProperties properties;
    private final ExecutorService executor;
    private final Map<String, ReviewRequest> pending = new ConcurrentHashMap<>();
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final Set<String> reviewedCommits = Collections.synchronizedSet(Collections.newSetFromMap(
            new LinkedHashMap<>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                    return size() > REMEMBERED_COMMITS;
                }
            }));

    public ReviewService(ReviewEngine engine, ReviewBotProperties properties, ExecutorService executor) {
        this.engine = engine;
        this.properties = properties;
        this.executor = executor;
    }

    public record ReviewRequest(String workspace, String repo, long prId, String sourceCommit, boolean force, String reason) {
        String key() {
            return workspace + "/" + repo + "#" + prId;
        }
    }

    public record Decision(boolean accepted, String reason) {}

    /** Decides synchronously (cheap) whether an event triggers a review, and if so schedules it. */
    public Decision handleEvent(String eventKey, JsonNode payload) {
        if (eventKey == null) {
            return new Decision(false, "missing X-Event-Key");
        }
        JsonNode pr = payload.path("pullrequest");
        JsonNode repository = payload.path("repository");
        String fullName = repository.path("full_name").asText("");
        int slash = fullName.indexOf('/');
        if (pr.isMissingNode() || slash < 0) {
            return new Decision(false, "not a pull request event");
        }
        String workspace = repository.path("workspace").path("slug").asText(fullName.substring(0, slash));
        String repo = fullName.substring(slash + 1);
        long prId = pr.path("id").asLong(-1);
        String commit = pr.path("source").path("commit").path("hash").asText("");
        boolean draft = pr.path("draft").asBoolean(false);
        String state = pr.path("state").asText("OPEN");
        if (prId < 0) {
            return new Decision(false, "pull request id missing");
        }
        if (!"OPEN".equalsIgnoreCase(state)) {
            return new Decision(false, "pull request is " + state);
        }

        return switch (eventKey) {
            case "pullrequest:created", "pullrequest:updated" -> {
                if (draft && properties.review().skipDrafts()) {
                    yield new Decision(false, "draft pull request");
                }
                if (!commit.isEmpty() && reviewedCommits.contains(key(workspace, repo, prId, commit))) {
                    yield new Decision(false, "commit already reviewed");
                }
                yield submit(new ReviewRequest(workspace, repo, prId, commit, false, eventKey));
            }
            case "pullrequest:comment_created" -> {
                String raw = payload.path("comment").path("content").path("raw").asText("");
                if (Markers.isBotComment(raw)) {
                    yield new Decision(false, "comment by the bot");
                }
                String phrase = properties.review().triggerPhrase().toLowerCase(Locale.ROOT);
                if (!raw.toLowerCase(Locale.ROOT).contains(phrase)) {
                    yield new Decision(false, "comment does not contain the trigger phrase");
                }
                yield submit(new ReviewRequest(workspace, repo, prId, commit, true, "manual re-run"));
            }
            default -> new Decision(false, "event " + eventKey + " is not handled");
        };
    }

    public Decision submit(ReviewRequest request) {
        String key = request.key();
        if (!running.add(key)) {
            pending.merge(key, request, (old, neu) -> neu.force() || !old.force() ? neu : old);
            log.info("Review of {} already running; queued {} for afterwards", key, request.reason());
            return new Decision(true, "queued after the running review");
        }
        executor.execute(() -> runLoop(request));
        return new Decision(true, "review scheduled");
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
            ReviewOutcome outcome = engine.run(request.workspace(), request.repo(), request.prId(),
                    new ReviewEngine.Options(request.force(), false));
            String commit = outcome.pr().sourceCommit();
            reviewedCommits.add(key(request.workspace(), request.repo(), request.prId(), commit));
            if (outcome.isSkipped()) {
                log.info("Review of {} skipped: {}", request.key(), outcome.skippedReason());
            } else {
                log.info("Review of {} done ({}): {} findings", request.key(), request.reason(), outcome.findings().size());
            }
        } catch (RuntimeException e) {
            log.error("Review of {} failed: {}", request.key(), e.getMessage(), e);
        }
    }

    private static String key(String workspace, String repo, long prId, String commit) {
        String c = commit.length() > 12 ? commit.substring(0, 12) : commit;
        return workspace + "/" + repo + "#" + prId + "@" + c;
    }
}
