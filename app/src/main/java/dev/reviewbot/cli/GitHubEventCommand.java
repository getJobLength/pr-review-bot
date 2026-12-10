package dev.reviewbot.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.host.HostRegistry;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.llm.LlmException;
import dev.reviewbot.review.BotCommand;
import dev.reviewbot.review.ConversationService;
import dev.reviewbot.review.Markers;
import dev.reviewbot.review.ModelAccessException;
import dev.reviewbot.review.ReviewEngine;
import dev.reviewbot.review.ReviewEngine.Mode;
import dev.reviewbot.review.ReviewOutcome;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * {@code java -jar pr-review-bot.jar github-event [--event NAME] [--payload FILE]}: handles one GitHub event, the way
 * the webhook server would, but synchronously. Made for GitHub Actions, where the event name and payload come from
 * {@code GITHUB_EVENT_NAME} and {@code GITHUB_EVENT_PATH} and the token from {@code GITHUB_TOKEN}.
 *
 * <ul>
 *   <li>{@code pull_request} (opened, synchronize, reopened, ready_for_review): automatic (incremental) review;</li>
 *   <li>{@code issue_comment} / {@code pull_request_review_comment} (created): commands, questions and thread
 *       replies.</li>
 * </ul>
 */
@Component
@Profile("cli")
public class GitHubEventCommand implements CommandLineRunner, ExitCodeGenerator {

    public static final String COMMAND = "github-event";
    private static final Set<String> REVIEW_ACTIONS = Set.of("opened", "synchronize", "reopened", "ready_for_review");

    private final ReviewEngine engine;
    private final HostRegistry hosts;
    private final ConversationService conversation;
    private final ReviewBotProperties properties;
    private final ObjectMapper mapper;
    private final Map<String, String> env;
    private final PrintStream out;
    private int exitCode;

    @Autowired
    public GitHubEventCommand(ReviewEngine engine, HostRegistry hosts, ConversationService conversation,
            ReviewBotProperties properties, ObjectMapper mapper) {
        this(engine, hosts, conversation, properties, mapper, System.getenv(), System.out);
    }

    GitHubEventCommand(ReviewEngine engine, HostRegistry hosts, ConversationService conversation,
            ReviewBotProperties properties, ObjectMapper mapper, Map<String, String> env, PrintStream out) {
        this.engine = engine;
        this.hosts = hosts;
        this.conversation = conversation;
        this.properties = properties;
        this.mapper = mapper;
        this.env = env;
        this.out = out;
    }

    @Override
    public void run(String... args) {
        if (args.length == 0 || !COMMAND.equals(args[0])) {
            return;
        }
        Map<String, String> opts = CliRunner.parse(args);
        String event = opts.getOrDefault("event", env.get("GITHUB_EVENT_NAME"));
        String path = opts.getOrDefault("payload", env.get("GITHUB_EVENT_PATH"));
        if (event == null || path == null) {
            out.println("Usage: github-event [--event <name>] [--payload <file>]"
                    + "\n       (defaults: GITHUB_EVENT_NAME and GITHUB_EVENT_PATH)");
            exitCode = 2;
            return;
        }
        try {
            exitCode = handle(event, mapper.readTree(Files.readString(Path.of(path))));
        } catch (ModelAccessException e) {
            exitCode = accessProblem(e.getMessage());
        } catch (IOException e) {
            out.println("Cannot read the event payload " + path + ": " + e.getMessage());
            exitCode = 2;
        } catch (RuntimeException e) {
            if (LlmException.isAccessProblem(e)) { // for example a question or chat reply
                exitCode = accessProblem(ModelAccessException.MESSAGE + " (" + e.getMessage() + ")");
                return;
            }
            out.println("Failed: " + e.getMessage());
            exitCode = 1;
        }
    }

    int handle(String event, JsonNode payload) {
        String owner = payload.path("repository").path("owner").path("login").asText("");
        String repo = payload.path("repository").path("name").asText("");
        String action = payload.path("action").asText("");
        if (owner.isEmpty() || repo.isEmpty()) {
            return ignore("no repository in the payload");
        }
        PullRequestHost host = hosts.get("github");
        switch (event) {
            case "pull_request", "pull_request_target" -> {
                JsonNode pr = payload.path("pull_request");
                if (!REVIEW_ACTIONS.contains(action)) {
                    return ignore("pull_request action " + action + " is not reviewed");
                }
                if (pr.path("draft").asBoolean(false) && properties.review().skipDrafts()) {
                    return ignore("draft pull request");
                }
                return review(host, new PrRef(owner, repo, pr.path("number").asLong()), Mode.AUTO);
            }
            case "issue_comment" -> {
                JsonNode issue = payload.path("issue");
                if (issue.path("pull_request").isMissingNode()) {
                    return ignore("comment is on an issue, not a pull request");
                }
                return comment(host, action, payload.path("comment"), new PrRef(owner, repo, issue.path("number").asLong()), false);
            }
            case "pull_request_review_comment" -> {
                return comment(host, action, payload.path("comment"),
                        new PrRef(owner, repo, payload.path("pull_request").path("number").asLong()), true);
            }
            default -> {
                return ignore("event " + event + " is not handled");
            }
        }
    }

    private int comment(PullRequestHost host, String action, JsonNode comment, PrRef ref, boolean inline) {
        if (!"created".equals(action)) {
            return ignore("comment action " + action);
        }
        String body = comment.path("body").asText("");
        if (Markers.isBotComment(body) || "Bot".equals(comment.path("user").path("type").asText())) {
            return ignore("comment by a bot");
        }
        JsonNode parent = comment.path("in_reply_to_id");
        Long parentId = parent.isNumber() ? parent.asLong() : null;
        BotCommand command = BotCommand.parse(body, properties.review().mention(), properties.review().triggerPhrase());
        switch (command) {
            case REVIEW -> {
                return review(host, ref, Mode.REVIEW);
            }
            case FULL_REVIEW -> {
                return review(host, ref, Mode.FULL);
            }
            case NONE -> {
                if (parentId == null) {
                    return ignore("comment is not for the bot");
                }
            }
            default -> { }
        }
        conversation.handle(host, new ConversationService.CommentEvent(host.platform(), ref, comment.path("id").asLong(),
                body, parentId, inline, comment.path("user").path("login").asText("")), command);
        out.println("Handled " + command.name().toLowerCase().replace('_', ' ') + " on " + ref);
        return 0;
    }

    private int review(PullRequestHost host, PrRef ref, Mode mode) {
        ReviewOutcome outcome;
        try {
            outcome = engine.run(host, ref, new ReviewEngine.Options(mode, false));
        } catch (ModelAccessException e) {
            try {
                host.publishSkipped(ref, host.getPullRequest(ref), ModelAccessException.MESSAGE,
                        "The model provider refused the request (invalid or expired API key, or no credit left), so "
                                + "nothing was posted. Update the API key secret or add credit, then push again or "
                                + "comment `" + properties.review().mention() + " review`.");
            } catch (RuntimeException ignored) {
                // the notice is best effort
            }
            throw e;
        }
        if (outcome.isSkipped()) {
            return ignore(outcome.skippedReason());
        }
        out.println("Reviewed " + ref + " (" + outcome.scope() + "): " + outcome.findings().size() + " inline comment(s), "
                + outcome.nitpicks().size() + " nitpick(s), " + outcome.outsideDiff().size() + " outside the diff"
                + (outcome.cost().describe().isEmpty() ? "" : "; cost " + outcome.cost().describe()));
        if (outcome.reviewErrors() > 0) {
            out.println("The review is incomplete: " + outcome.reviewErrors() + " batch(es) failed (see the log above)");
            return 1;
        }
        return 0;
    }

    /** A bad key or no credit is a setup problem, not a failed build: warn in the workflow log and exit 0. */
    private int accessProblem(String message) {
        // Workflow command data must escape %, CR and LF.
        out.println("::warning title=AI review skipped::"
                + message.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A"));
        out.println(message);
        return 0;
    }

    private int ignore(String reason) {
        out.println("Nothing to do: " + reason);
        return 0;
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
