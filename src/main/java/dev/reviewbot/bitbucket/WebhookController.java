package dev.reviewbot.bitbucket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.review.ReviewService;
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
 * Bitbucket Cloud webhook receiver. Verifies the signature, decides quickly whether to review, and answers 202 while
 * the review runs in the background.
 */
@RestController
public class WebhookController {

    private static final Logger log = LoggerFactory.getLogger(WebhookController.class);

    private final ReviewService reviewService;
    private final WebhookSignatureVerifier verifier;
    private final boolean allowUnsigned;
    private final ObjectMapper mapper;

    public WebhookController(ReviewService reviewService, ReviewBotProperties properties, ObjectMapper mapper) {
        this.reviewService = reviewService;
        this.verifier = new WebhookSignatureVerifier(properties.bitbucket().webhookSecret());
        this.allowUnsigned = properties.bitbucket().allowUnsignedWebhooks();
        this.mapper = mapper;
        if (!verifier.hasSecret()) {
            log.warn("reviewbot.bitbucket.webhook-secret is not set; webhooks will be {}",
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
                log.warn("Rejected webhook {} ({}): invalid signature", requestId, eventKey);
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
        ReviewService.Decision decision = reviewService.handleEvent(eventKey, json);
        log.info("Webhook {} {}: {}", eventKey, requestId == null ? "" : requestId, decision.reason());
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(Map.of("status", decision.accepted() ? "accepted" : "ignored", "reason", decision.reason()));
    }
}
