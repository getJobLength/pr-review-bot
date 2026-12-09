package dev.reviewbot.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.WebhookSignatureVerifier;
import dev.reviewbot.review.ConversationService;
import dev.reviewbot.review.Markers;
import dev.reviewbot.review.ReviewService;
import dev.reviewbot.review.ReviewService.Decision;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * GitHub App webhook receiver. Verifies {@code X-Hub-Signature-256}, decides quickly whether to review, and answers 202
 * while the review runs in the background.
 */
@RestController
public class GitHubWebhookController {

    private static final Logger log = LoggerFactory.getLogger(GitHubWebhookController.class);
    private static final Set<String> REVIEW_ACTIONS = Set.of("opened", "synchronize", "reopened", "ready_for_review");

    private final ReviewService reviewService;
    private final ReviewBotProperties properties;
    private final GitHubAppAuth auth;
    private final WebhookSignatureVerifier verifier;
    private final boolean allowUnsigned;
    private final ObjectMapper mapper;

    public GitHubWebhookController(ReviewService reviewService, ReviewBotProperties properties, GitHubProperties github,
            GitHubHost host, ObjectMapper mapper) {
        this.reviewService = reviewService;
        this.properties = properties;
        this.auth = host.auth();
        this.verifier = new WebhookSignatureVerifier(github.webhookSecret());
        this.allowUnsigned = github.allowUnsignedWebhooks();
        this.mapper = mapper;
        if (!verifier.hasSecret() && github.hasCredentials()) {
            log.warn("reviewbot.github.webhook-secret is not set; GitHub webhooks will be {}",
                    allowUnsigned ? "ACCEPTED WITHOUT VERIFICATION" : "rejected");
        }
    }

    @PostMapping("/webhook/github")
    public ResponseEntity<Map<String, Object>> receive(
            @RequestHeader(value = "X-GitHub-Event", required = false) String event,
            @RequestHeader(value = "X-Hub-Signature-256", required = false) String signature,
            @RequestHeader(value = "X-GitHub-Delivery", required = false) String delivery,
            @RequestBody(required = false) byte[] body) {
        byte[] payload = body == null ? new byte[0] : body;
        if (verifier.hasSecret()) {
            if (!verifier.verify(payload, signature)) {
                log.warn("Rejected GitHub webhook {} ({}): invalid signature", delivery, event);
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "invalid signature"));
            }
        } else if (!allowUnsigned) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "webhook secret not configured"));
        }
        if ("ping".equals(event)) {
            return ResponseEntity.ok(Map.of("status", "pong"));
        }
        JsonNode json;
        try {
            json = mapper.readTree(payload);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of("error", "invalid JSON"));
        }
        if (json == null || json.isMissingNode()) {
            return ResponseEntity.badRequest().body(Map.of("error", "empty body"));
        }
        Decision decision = handle(event, json);
        log.info("GitHub webhook {} {}: {}", event, delivery == null ? "" : delivery, decision.reason());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(Map.of("status", decision.accepted() ? "accepted" : "ignored", "reason", decision.reason()));
    }

    Decision handle(String event, JsonNode payload) {
        if (event == null) {
            return Decision.ignored("missing X-GitHub-Event");
        }
        String owner = payload.path("repository").path("owner").path("login").asText("");
        String repo = payload.path("repository").path("name").asText("");
        if (owner.isEmpty() || repo.isEmpty()) {
            return Decision.ignored("no repository in payload");
        }
        long installation = payload.path("installation").path("id").asLong(-1);
        if (installation > 0) {
            auth.rememberInstallation(owner, repo, installation);
        }
        String action = payload.path("action").asText("");

        return switch (event) {
            case "pull_request" -> {
                if (!REVIEW_ACTIONS.contains(action)) {
                    yield Decision.ignored("pull_request action " + action + " is not reviewed");
                }
                JsonNode pr = payload.path("pull_request");
                if (!"open".equalsIgnoreCase(pr.path("state").asText("open"))) {
                    yield Decision.ignored("pull request is " + pr.path("state").asText());
                }
                if (pr.path("draft").asBoolean(false) && properties.review().skipDrafts()) {
                    yield Decision.ignored("draft pull request");
                }
                PrRef ref = new PrRef(owner, repo, pr.path("number").asLong());
                String commit = pr.path("head").path("sha").asText("");
                if (reviewService.alreadyReviewed(GitHubHost.PLATFORM, ref, commit)) {
                    yield Decision.ignored("commit already reviewed");
                }
                yield reviewService.submit(new ReviewService.ReviewRequest(GitHubHost.PLATFORM, ref, commit, false,
                        "pull_request." + action));
            }
            case "issue_comment" -> {
                if (!"created".equals(action)) {
                    yield Decision.ignored("comment action " + action);
                }
                JsonNode issue = payload.path("issue");
                if (issue.path("pull_request").isMissingNode()) {
                    yield Decision.ignored("comment is on an issue, not a pull request");
                }
                yield comment(payload.path("comment"), new PrRef(owner, repo, issue.path("number").asLong()), false);
            }
            case "pull_request_review_comment" -> {
                if (!"created".equals(action)) {
                    yield Decision.ignored("comment action " + action);
                }
                JsonNode pr = payload.path("pull_request");
                yield comment(payload.path("comment"), new PrRef(owner, repo, pr.path("number").asLong()), true);
            }
            default -> Decision.ignored("event " + event + " is not handled");
        };
    }

    /** Commands ("@reviewbot review", "pause", ...), questions to the bot and replies in the bot's threads. */
    private Decision comment(JsonNode comment, PrRef ref, boolean inline) {
        String body = comment.path("body").asText("");
        if (Markers.isBotComment(body) || "Bot".equals(comment.path("user").path("type").asText())) {
            return Decision.ignored("comment by a bot");
        }
        JsonNode parent = comment.path("in_reply_to_id");
        return reviewService.handleComment(new ConversationService.CommentEvent(GitHubHost.PLATFORM, ref,
                comment.path("id").asLong(), body, parent.isNumber() ? parent.asLong() : null, inline,
                comment.path("user").path("login").asText("")));
    }
}
