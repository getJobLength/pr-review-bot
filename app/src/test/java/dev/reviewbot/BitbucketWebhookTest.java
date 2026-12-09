package dev.reviewbot;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.host.WebhookSignatureVerifier;
import dev.reviewbot.review.ReviewEngine;
import dev.reviewbot.review.ReviewOutcome;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** Boots the full application (no API keys needed) and drives the webhook endpoint. */
@SpringBootTest(properties = {
        "reviewbot.bitbucket.webhook-secret=test-secret",
        "reviewbot.review.trigger-phrase=@reviewbot review"})
@AutoConfigureMockMvc
class BitbucketWebhookTest {

    private static final WebhookSignatureVerifier SIGNER = new WebhookSignatureVerifier("test-secret");

    @Autowired
    MockMvc mvc;

    @MockitoBean
    ReviewEngine engine;

    @BeforeEach
    void stubEngine() {
        when(engine.run(any(), any(), any())).thenReturn(ReviewOutcome.skipped(
                new PullRequestInfo("acme", "shop", 7, "", "", "", "OPEN", false, "", "abc", "", ""), "test"));
    }

    private static String prEvent(String commit, boolean draft) {
        return """
                {"repository":{"full_name":"acme/shop","workspace":{"slug":"acme"}},
                 "pullrequest":{"id":7,"state":"OPEN","draft":%s,"source":{"commit":{"hash":"%s"}}}}
                """.formatted(draft, commit);
    }

    private org.springframework.test.web.servlet.ResultActions send(String event, String body, String signature) throws Exception {
        var request = post("/webhook/bitbucket")
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-Event-Key", event)
                .content(body);
        if (signature != null) {
            request.header("X-Hub-Signature", signature);
        }
        return mvc.perform(request);
    }

    private static String sign(String body) {
        return SIGNER.sign(body.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void createdEventIsAcceptedAndReviewedAsynchronously() throws Exception {
        String body = prEvent("c0ffee000001", false);
        send("pullrequest:created", body, sign(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("accepted"));
        verify(engine, timeout(5000)).run(any(), eq(new PrRef("acme", "shop", 7)), eq(new ReviewEngine.Options(false, false)));
    }

    @Test
    void invalidOrMissingSignatureIsRejected() throws Exception {
        String body = prEvent("c0ffee000002", false);
        send("pullrequest:created", body, "sha256=" + "0".repeat(64)).andExpect(status().isUnauthorized());
        send("pullrequest:created", body, null).andExpect(status().isUnauthorized());
        send("pullrequest:created", body, sign(body + " ")).andExpect(status().isUnauthorized());
        verify(engine, after(300).never()).run(any(), any(), any());
    }

    @Test
    void updatedEventForAlreadyReviewedCommitIsSkipped() throws Exception {
        String body = prEvent("abc", false); // the stubbed engine reports commit "abc" as reviewed
        send("pullrequest:updated", body, sign(body)).andExpect(status().isAccepted());
        verify(engine, timeout(5000)).run(any(), eq(new PrRef("acme", "shop", 7)), any());

        send("pullrequest:updated", body, sign(body))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("ignored"))
                .andExpect(jsonPath("$.reason").value("commit already reviewed"));
    }

    @Test
    void draftsAreSkipped() throws Exception {
        String body = prEvent("c0ffee000003", true);
        send("pullrequest:created", body, sign(body)).andExpect(jsonPath("$.reason").value("draft pull request"));
    }

    @Test
    void triggerCommentForcesReviewButBotCommentsDoNot() throws Exception {
        String manual = """
                {"repository":{"full_name":"acme/shop"},
                 "pullrequest":{"id":8,"state":"OPEN","source":{"commit":{"hash":"c0ffee000004"}}},
                 "comment":{"content":{"raw":"Could you @ReviewBot review this again?"}}}
                """;
        send("pullrequest:comment_created", manual, sign(manual)).andExpect(jsonPath("$.status").value("accepted"));
        verify(engine, timeout(5000)).run(any(), eq(new PrRef("acme", "shop", 8)), eq(new ReviewEngine.Options(ReviewEngine.Mode.REVIEW, false)));

        String own = """
                {"repository":{"full_name":"acme/shop"},
                 "pullrequest":{"id":9,"state":"OPEN","source":{"commit":{"hash":"c0ffee000005"}}},
                 "comment":{"content":{"raw":"Comment `@reviewbot review` to re-run.\\n\\n<!-- reviewbot:summary commit=x -->"}}}
                """;
        send("pullrequest:comment_created", own, sign(own)).andExpect(jsonPath("$.reason").value("comment by the bot"));

        String unrelated = manual.replace("@ReviewBot review this again", "LGTM");
        send("pullrequest:comment_created", unrelated, sign(unrelated)).andExpect(jsonPath("$.status").value("ignored"));
        verify(engine, after(300).never()).run(any(), eq(new PrRef("acme", "shop", 9)), any());
    }

    @Test
    void unhandledEventsAndPingAreAcknowledged() throws Exception {
        String body = "{}";
        send("diagnostics:ping", body, sign(body)).andExpect(status().isOk());
        String merged = prEvent("c0ffee000006", false).replace("\"OPEN\"", "\"MERGED\"");
        send("pullrequest:fulfilled", merged, sign(merged)).andExpect(jsonPath("$.status").value("ignored"));
    }

    @Test
    void healthEndpointIsUp() throws Exception {
        mvc.perform(get("/actuator/health")).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("UP"));
    }
}
