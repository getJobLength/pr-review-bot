package dev.reviewbot.bitbucket;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Bitbucket Cloud webhook receiver. Verifies {@code X-Hub-Signature}, decides quickly whether to review, and answers
 * 202 while the review runs in the background.
 */
@RestController
public class BitbucketWebhookController {

    private static final Logger log = LoggerFactory.getLogger(BitbucketWebhookController.class);

    private final ReviewService reviewService;
    private final ReviewBotProperties properties;
    private final WebhookSignatureVerifier verifier;
    private final boolean allowUnsigned;
    private final ObjectMapper mapper;

    public BitbucketWebhookController(ReviewService reviewService, ReviewBotProperties properties,
            BitbucketProperties bitbucket, ObjectMapper mapper) {
        this.reviewService = reviewService;
        this.properties = properties;
        this.verifier = new WebhookSignatureVerifier(bitbucket.webhookSecret());
        this.allowUnsigned = bitbucket.allowUnsignedWebhooks();
        this.mapper = mapper;
        if (!verifier.hasSecret() && bitbucket.hasCredentials()) {
            log.warn("reviewbot.bitbucket.webhook-secret is not set; Bitbucket webhooks will be {}",
                    allowUnsigned ? "ACCEPTED WITHOUT VERIFICATION" : "rejected");
        }
    }

    @PostMapping("/webhook/bitbucket")
    public ResponseEntity<Map<String, Object>> receive(
            @RequestHeader(value = "X-Event-Key", required = false) String eventKey,
            @RequestHeader(value = "X-Hub-Signature", required = false) String signature,
            @RequestHeader(value = "X-Request-UUID", required = false) String requestId,
            @RequestBody(required = false) byte[] body) {
        byte[] payload = body == null ? new byte[0] : body;
        if (verifier.hasSecret()) {
            if (!verifier.verify(payload, signature)) {
                log.warn("Rejected Bitbucket webhook {} ({}): invalid signature", requestId, eventKey);
                return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "invalid signature"));
            }
        } else if (!allowUnsigned) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "webhook secret not configured"));
        }

        if ("diagnostics:ping".equals(eventKey)) {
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
        Decision decision = handle(eventKey, json);
        log.info("Bitbucket webhook {} {}: {}", eventKey, requestId == null ? "" : requestId, decision.reason());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(Map.of("status", decision.accepted() ? "accepted" : "ignored", "reason", decision.reason()));
    }

    Decision handle(String eventKey, JsonNode payload) {
        if (eventKey == null) {
            return Decision.ignored("missing X-Event-Key");
        }
        JsonNode pr = payload.path("pullrequest");
        JsonNode repository = payload.path("repository");
        String fullName = repository.path("full_name").asText("");
        int slash = fullName.indexOf('/');
        if (pr.isMissingNode() || slash < 0) {
            return Decision.ignored("not a pull request event");
        }
        String workspace = repository.path("workspace").path("slug").asText(fullName.substring(0, slash));
        long prId = pr.path("id").asLong(-1);
        if (prId < 0) {
            return Decision.ignored("pull request id missing");
        }
        String state = pr.path("state").asText("OPEN");
        if (!"OPEN".equalsIgnoreCase(state)) {
            return Decision.ignored("pull request is " + state);
        }
        PrRef ref = new PrRef(workspace, fullName.substring(slash + 1), prId);
        String commit = pr.path("source").path("commit").path("hash").asText("");

        return switch (eventKey) {
            case "pullrequest:created", "pullrequest:updated" -> {
                if (pr.path("draft").asBoolean(false) && properties.review().skipDrafts()) {
                    yield Decision.ignored("draft pull request");
                }
                if (reviewService.alreadyReviewed(BitbucketHost.PLATFORM, ref, commit)) {
                    yield Decision.ignored("commit already reviewed");
                }
                yield reviewService.submit(new ReviewService.ReviewRequest(BitbucketHost.PLATFORM, ref, commit, false, eventKey));
            }
            case "pullrequest:comment_created" -> {
                JsonNode comment = payload.path("comment");
                String raw = comment.path("content").path("raw").asText("");
                if (Markers.isBotComment(raw)) {
                    yield Decision.ignored("comment by the bot");
                }
                JsonNode parent = comment.path("parent").path("id");
                JsonNode inline = comment.path("inline");
                yield reviewService.handleComment(new ConversationService.CommentEvent(BitbucketHost.PLATFORM, ref,
                        comment.path("id").asLong(), raw, parent.isNumber() ? parent.asLong() : null,
                        !inline.isMissingNode() && !inline.isNull(),
                        comment.path("user").path("display_name").asText("")));
            }
            default -> Decision.ignored("event " + eventKey + " is not handled");
        };
    }
}
