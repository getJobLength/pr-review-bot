package dev.reviewbot;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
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
import org.springframework.test.web.servlet.ResultActions;

/** Boots the full application and drives the GitHub App webhook endpoint. */
@SpringBootTest(properties = "reviewbot.github.webhook-secret=gh-secret")
@AutoConfigureMockMvc
class GitHubWebhookTest {

    private static final WebhookSignatureVerifier SIGNER = new WebhookSignatureVerifier("gh-secret");

    @Autowired
    MockMvc mvc;

    @MockitoBean
    ReviewEngine engine;

    @MockitoBean
    dev.reviewbot.review.ConversationService conversation;

    @Test
    void commandsQuestionsAndThreadRepliesGoToTheConversationService() throws Exception {
        String pause = """
                {"action":"created","repository":{"name":"app","owner":{"login":"octo"}},
                 "issue":{"number":20,"pull_request":{"url":"x"}},
                 "comment":{"id":501,"body":"@reviewbot pause","user":{"type":"User","login":"dana"}}}
                """;
        send("issue_comment", pause, true).andExpect(jsonPath("$.reason").value("pause scheduled"));
        verify(conversation, timeout(5000)).handle(any(), argThat(e -> e.commentId() == 501 && !e.inline()),
                eq(dev.reviewbot.review.BotCommand.PAUSE));

        String threadReply = """
                {"action":"created","repository":{"name":"app","owner":{"login":"octo"}},
                 "pull_request":{"number":21,"head":{"sha":"s21"}},
                 "comment":{"id":601,"in_reply_to_id":600,"body":"Is this really a bug?","user":{"type":"User","login":"dana"}}}
                """;
        send("pull_request_review_comment", threadReply, true).andExpect(jsonPath("$.status").value("accepted"));
        verify(conversation, timeout(5000)).handle(any(),
                argThat(e -> e.commentId() == 601 && e.parentId() == 600L && e.inline() && e.author().equals("dana")),
                eq(dev.reviewbot.review.BotCommand.NONE));

        String chatter = pause.replace("@reviewbot pause", "Looks good to me").replace("501", "502");
        send("issue_comment", chatter, true).andExpect(jsonPath("$.status").value("ignored"));
        verify(engine, after(300).never()).run(any(), eq(new PrRef("octo", "app", 20)), any());
    }

    @BeforeEach
    void stubEngine() {
        when(engine.run(any(), any(), any())).thenReturn(ReviewOutcome.skipped(
                new PullRequestInfo("octo", "app", 3, "", "", "", "open", false, "", "abc", "", ""), "test"));
    }

    private ResultActions send(String event, String body, boolean signed) throws Exception {
        var request = post("/webhook/github").contentType(MediaType.APPLICATION_JSON)
                .header("X-GitHub-Event", event).header("X-GitHub-Delivery", "d-1").content(body);
        if (signed) {
            // GitHub's X-Hub-Signature-256 uses the same "sha256=<hex>" HMAC format.
            request.header("X-Hub-Signature-256", SIGNER.sign(body.getBytes(StandardCharsets.UTF_8)));
        }
        return mvc.perform(request);
    }

    private static String prEvent(String action, long number, String sha, boolean draft) {
        return """
                {"action":"%s","installation":{"id":555},
                 "repository":{"name":"app","owner":{"login":"octo"}},
                 "pull_request":{"number":%d,"state":"open","draft":%s,"head":{"sha":"%s"}}}
                """.formatted(action, number, draft, sha);
    }

    private static boolean github(dev.reviewbot.host.PullRequestHost host) {
        return host != null && host.platform().equals("github");
    }

    @Test
    void openedPullRequestIsReviewedWithTheGitHubHost() throws Exception {
        send("pull_request", prEvent("opened", 3, "sha-open", false), true)
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("accepted"));
        verify(engine, timeout(5000)).run(argThat(GitHubWebhookTest::github), eq(new PrRef("octo", "app", 3)),
                eq(new ReviewEngine.Options(false, false)));
    }

    @Test
    void synchronizeAndReadyForReviewAreReviewedButDraftsAndClosedAreNot() throws Exception {
        send("pull_request", prEvent("synchronize", 4, "sha-sync", false), true).andExpect(jsonPath("$.status").value("accepted"));
        verify(engine, timeout(5000)).run(any(), eq(new PrRef("octo", "app", 4)), any());

        send("pull_request", prEvent("opened", 5, "sha-draft", true), true)
                .andExpect(jsonPath("$.reason").value("draft pull request"));
        send("pull_request", prEvent("closed", 6, "sha-closed", false), true).andExpect(jsonPath("$.status").value("ignored"));
        send("pull_request", prEvent("ready_for_review", 7, "sha-ready", false), true)
                .andExpect(jsonPath("$.status").value("accepted"));
        verify(engine, timeout(5000)).run(any(), eq(new PrRef("octo", "app", 7)), any());
        verify(engine, after(300).never()).run(any(), eq(new PrRef("octo", "app", 5)), any());
        verify(engine, never()).run(any(), eq(new PrRef("octo", "app", 6)), any());
    }

    @Test
    void triggerCommentOnPullRequestForcesARerun() throws Exception {
        String comment = """
                {"action":"created","repository":{"name":"app","owner":{"login":"octo"}},
                 "issue":{"number":8,"pull_request":{"url":"x"}},
                 "comment":{"body":"Please @ReviewBot review again","user":{"type":"User"}}}
                """;
        send("issue_comment", comment, true).andExpect(jsonPath("$.status").value("accepted"));
        verify(engine, timeout(5000)).run(any(), eq(new PrRef("octo", "app", 8)), eq(new ReviewEngine.Options(ReviewEngine.Mode.REVIEW, false)));

        String onIssue = comment.replace("\"pull_request\":{\"url\":\"x\"}", "\"title\":\"bug\"").replace("\"number\":8", "\"number\":9");
        send("issue_comment", onIssue, true).andExpect(jsonPath("$.status").value("ignored"));
        String fromBot = comment.replace("\"User\"", "\"Bot\"").replace("\"number\":8", "\"number\":10");
        send("issue_comment", fromBot, true).andExpect(jsonPath("$.reason").value("comment by a bot"));

        String reviewComment = """
                {"action":"created","repository":{"name":"app","owner":{"login":"octo"}},
                 "pull_request":{"number":11,"head":{"sha":"s11"}},
                 "comment":{"body":"@reviewbot review","user":{"type":"User"}}}
                """;
        send("pull_request_review_comment", reviewComment, true).andExpect(jsonPath("$.status").value("accepted"));
        verify(engine, timeout(5000)).run(any(), eq(new PrRef("octo", "app", 11)), eq(new ReviewEngine.Options(ReviewEngine.Mode.REVIEW, false)));
    }

    @Test
    void unsignedOrWronglySignedRequestsAreRejectedAndPingAnswered() throws Exception {
        String body = prEvent("opened", 12, "sha-x", false);
        send("pull_request", body, false).andExpect(status().isUnauthorized());
        mvc.perform(post("/webhook/github").contentType(MediaType.APPLICATION_JSON).header("X-GitHub-Event", "pull_request")
                        .header("X-Hub-Signature-256", "sha256=00").content(body))
                .andExpect(status().isUnauthorized());
        send("ping", "{\"zen\":\"Keep it logically awesome.\"}", true).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("pong"));
        verify(engine, after(300).never()).run(any(), eq(new PrRef("octo", "app", 12)), any());
    }
}
