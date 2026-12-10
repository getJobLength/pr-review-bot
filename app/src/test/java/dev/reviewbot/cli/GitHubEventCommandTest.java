package dev.reviewbot.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.TestSupport;
import dev.reviewbot.host.HostRegistry;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.review.BotCommand;
import dev.reviewbot.review.ConversationService;
import dev.reviewbot.review.ReviewEngine;
import dev.reviewbot.review.ReviewEngine.Mode;
import dev.reviewbot.review.ReviewOutcome;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class GitHubEventCommandTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final PrRef REF = new PrRef("octo", "app", 4);
    private static final String REPO = "\"repository\":{\"name\":\"app\",\"owner\":{\"login\":\"octo\"}}";

    private final ReviewEngine engine = mock(ReviewEngine.class);
    private final ConversationService conversation = mock(ConversationService.class);
    private final PullRequestHost github = mock(PullRequestHost.class);
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

    private GitHubEventCommand command(Map<String, String> env) {
        when(github.platform()).thenReturn("github");
        when(engine.run(any(), any(), any())).thenReturn(ReviewOutcome.skipped(
                new PullRequestInfo("octo", "app", 4, "", "", "", "open", false, "", "abc", "", ""), "already reviewed"));
        return new GitHubEventCommand(engine, new HostRegistry(List.of(github)), conversation,
                TestSupport.properties(Map.of()), M, env, new PrintStream(buffer, true, StandardCharsets.UTF_8));
    }

    private String output() {
        return buffer.toString(StandardCharsets.UTF_8);
    }

    @Test
    void pullRequestEventsRunAnAutomaticReviewFromTheActionsEnvironment(@TempDir Path dir) throws Exception {
        Path payload = dir.resolve("event.json");
        Files.writeString(payload, "{\"action\":\"synchronize\"," + REPO + ",\"pull_request\":{\"number\":4,\"draft\":false}}");
        GitHubEventCommand c = command(Map.of("GITHUB_EVENT_NAME", "pull_request", "GITHUB_EVENT_PATH", payload.toString()));

        c.run("github-event");

        assertThat(c.getExitCode()).isZero();
        verify(engine).run(eq(github), eq(REF), argThat(o -> o.mode() == Mode.AUTO && !o.dryRun()));
        assertThat(output()).contains("Nothing to do: already reviewed");
    }

    @Test
    void anInvalidKeyOrNoCreditEndsNeutralWithoutFailingTheWorkflow(@TempDir Path dir) throws Exception {
        Path payload = dir.resolve("event.json");
        Files.writeString(payload, "{\"action\":\"synchronize\"," + REPO + ",\"pull_request\":{\"number\":4,\"draft\":false}}");
        GitHubEventCommand c = command(Map.of("GITHUB_EVENT_NAME", "pull_request", "GITHUB_EVENT_PATH", payload.toString()));
        PullRequestInfo pr = new PullRequestInfo("octo", "app", 4, "", "", "", "open", false, "", "abc", "", "");
        when(github.getPullRequest(REF)).thenReturn(pr);
        when(engine.run(any(), any(), any())).thenThrow(new dev.reviewbot.review.ModelAccessException("HTTP 401",
                new dev.reviewbot.llm.LlmException("claude", 401, false, "HTTP 401: invalid x-api-key", null)));

        c.run("github-event");

        assertThat(c.getExitCode()).isZero();
        verify(github).publishSkipped(eq(REF), eq(pr), eq("AI review skipped: API key invalid or out of credit"), any());
        assertThat(output()).contains("::warning title=AI review skipped::AI review skipped: API key invalid or out of credit");
    }

    @Test
    void draftsClosedActionsAndOtherCommandsAreIgnored() throws Exception {
        GitHubEventCommand c = command(Map.of());
        assertThat(c.handle("pull_request", M.readTree("{\"action\":\"opened\"," + REPO + ",\"pull_request\":{\"number\":4,\"draft\":true}}"))).isZero();
        assertThat(c.handle("pull_request", M.readTree("{\"action\":\"closed\"," + REPO + ",\"pull_request\":{\"number\":4}}"))).isZero();
        c.run("review", "--owner", "x");
        verifyNoInteractions(engine);
        assertThat(output()).contains("draft pull request", "action closed is not reviewed");
    }

    @Test
    void commentCommandsQuestionsAndThreadReplies() throws Exception {
        GitHubEventCommand c = command(Map.of());
        String issue = "{\"action\":\"created\"," + REPO + ",\"issue\":{\"number\":4,\"pull_request\":{}},"
                + "\"comment\":{\"id\":9,\"body\":\"%s\",\"user\":{\"login\":\"dana\",\"type\":\"User\"}}}";

        c.handle("issue_comment", M.readTree(issue.formatted("@reviewbot full review")));
        verify(engine).run(eq(github), eq(REF), argThat(o -> o.mode() == Mode.FULL));

        c.handle("issue_comment", M.readTree(issue.formatted("@reviewbot pause")));
        verify(conversation).handle(eq(github), argThat(e -> e.commentId() == 9 && e.ref().equals(REF)), eq(BotCommand.PAUSE));

        c.handle("issue_comment", M.readTree(issue.formatted("Looks good")));
        c.handle("issue_comment", M.readTree(issue.formatted("@reviewbot pause").replace("\"User\"", "\"Bot\"")));
        assertThat(output()).contains("comment is not for the bot", "comment by a bot");

        c.handle("pull_request_review_comment", M.readTree("{\"action\":\"created\"," + REPO + ",\"pull_request\":{\"number\":4},"
                + "\"comment\":{\"id\":12,\"in_reply_to_id\":11,\"body\":\"Why?\",\"user\":{\"login\":\"dana\",\"type\":\"User\"}}}"));
        verify(conversation).handle(eq(github), argThat(e -> Long.valueOf(11).equals(e.parentId()) && e.inline()), eq(BotCommand.NONE));
    }

    @Test
    void missingEnvironmentPrintsUsage() {
        GitHubEventCommand c = command(Map.of());
        c.run("github-event");
        assertThat(c.getExitCode()).isEqualTo(2);
        assertThat(output()).contains("Usage: github-event");
    }
}
