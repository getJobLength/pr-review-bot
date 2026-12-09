package dev.reviewbot.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.reviewbot.bitbucket.PullRequestInfo;
import dev.reviewbot.review.Category;
import dev.reviewbot.review.CommentFormatter;
import dev.reviewbot.review.Finding;
import dev.reviewbot.review.Markers;
import dev.reviewbot.review.PrSummary;
import dev.reviewbot.review.ReviewEngine;
import dev.reviewbot.review.ReviewOutcome;
import dev.reviewbot.review.Severity;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class CliRunnerTest {

    private final ReviewEngine engine = mock(ReviewEngine.class);
    private final CommentFormatter formatter = new CommentFormatter(new Markers("html-comment"), "@reviewbot review");
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private final CliRunner runner = new CliRunner(engine, formatter, new PrintStream(buffer, true, StandardCharsets.UTF_8));

    @Test
    void parsesSpaceAndEqualsSeparatedOptions() {
        assertThat(CliRunner.parse(new String[] {"review", "--workspace", "acme", "--repo=shop", "--pr", "7", "--dry-run"}))
                .containsEntry("workspace", "acme").containsEntry("repo", "shop").containsEntry("pr", "7")
                .containsEntry("dry-run", "true");
    }

    @Test
    void dryRunPrintsSummaryAndInlineComments() {
        PullRequestInfo pr = new PullRequestInfo("acme", "shop", 7, "t", "", "", "OPEN", false, "f", "abc123", "main", "def");
        ReviewOutcome outcome = new ReviewOutcome(pr, new PrSummary("Overview text", List.of(), "low", "", "haiku"), null,
                List.of(new Finding("A.java", 3, Severity.MAJOR, Category.BUG, "Bad thing", "Because", null, List.of("opus"))),
                List.of(), 0, 0, 0, Severity.MINOR, "opus", null);
        when(engine.run(eq("acme"), eq("shop"), eq(7L), any())).thenReturn(outcome);

        runner.run("review", "--workspace", "acme", "--repo", "shop", "--pr", "7", "--dry-run");

        String out = buffer.toString(StandardCharsets.UTF_8);
        assertThat(out).contains("DRY RUN", "Overview text", ">>> A.java:3", "Bad thing");
        assertThat(runner.getExitCode()).isZero();
    }

    @Test
    void missingArgumentsPrintUsage() {
        runner.run("review", "--workspace", "acme");
        assertThat(buffer.toString(StandardCharsets.UTF_8)).contains("Usage:");
        assertThat(runner.getExitCode()).isEqualTo(2);
        verifyNoInteractions(engine);
    }
}
