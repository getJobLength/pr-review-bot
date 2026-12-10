package dev.reviewbot.review;

import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.context.RepoGuidelines;
import dev.reviewbot.context.RepoGuidelinesLoader;
import dev.reviewbot.diff.DiffParser;
import dev.reviewbot.diff.DiffRenderer;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.learn.Learning;
import dev.reviewbot.learn.LearningStore;
import dev.reviewbot.learn.LearningsMarkdown;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.llm.FallbackLlmProvider;
import dev.reviewbot.llm.LlmProvider;
import dev.reviewbot.llm.ProviderRegistry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Everything the bot does in reply to a comment other than reviewing: answering questions (in a thread under one of
 * its comments, or when mentioned), and the pause / resume / summary / resolve / help commands. State such as "paused"
 * is kept in the summary comment, so nothing needs a database.
 */
public class ConversationService {

    private static final Logger log = LoggerFactory.getLogger(ConversationService.class);
    private static final int MAX_MESSAGE_CHARS = 4000;
    private static final int FILE_WINDOW = 60;

    private final ReviewBotProperties properties;
    private final ProviderRegistry providers;
    private final RepoGuidelinesLoader guidelinesLoader;
    private final CommentFormatter formatter;
    private final ReviewEngine engine;
    private final LearningStore learnings;

    public ConversationService(ReviewBotProperties properties, ProviderRegistry providers,
            RepoGuidelinesLoader guidelinesLoader, CommentFormatter formatter, ReviewEngine engine) {
        this(properties, providers, guidelinesLoader, formatter, engine, LearningStore.NONE);
    }

    public ConversationService(ReviewBotProperties properties, ProviderRegistry providers,
            RepoGuidelinesLoader guidelinesLoader, CommentFormatter formatter, ReviewEngine engine,
            LearningStore learnings) {
        this.learnings = learnings;
        this.properties = properties;
        this.providers = providers;
        this.guidelinesLoader = guidelinesLoader;
        this.formatter = formatter;
        this.engine = engine;
    }

    /** A new comment on a pull request, as reported by a webhook. */
    public record CommentEvent(String platform, PrRef ref, long commentId, String body, Long parentId, boolean inline,
            String author) {}

    public void handle(PullRequestHost host, CommentEvent event, BotCommand command) {
        switch (command) {
            case PAUSE -> setPaused(host, event, true);
            case RESUME -> setPaused(host, event, false);
            case HELP -> reply(host, event, formatter.help());
            case RESOLVE -> {
                int n = host.resolveBotComments(event.ref());
                reply(host, event, formatter.reply(n > 0 ? "Resolved " + n + " review thread(s)."
                        : "There were no open review threads of mine to resolve."));
            }
            case SUMMARY -> {
                PrSummary s = engine.regenerateSummary(host, event.ref());
                reply(host, event, formatter.reply(s.highlights().isEmpty()
                        ? "I regenerated the summary, but it had no highlights to put in the description."
                        : "Updated the summary in the pull request description."));
            }
            case LEARN -> learn(host, event);
            case LEARNINGS -> listLearnings(host, event);
            case FORGET -> forget(host, event);
            case CHAT -> answer(host, event, true);
            case NONE -> answer(host, event, false);
            default -> throw new IllegalArgumentException("Not a conversation command: " + command);
        }
    }

    // ---------------------------------------------------------------- pause / resume

    void setPaused(PullRequestHost host, CommentEvent event, boolean paused) {
        PrRef ref = event.ref();
        Optional<HostComment> summary = ReviewPublisher.latestSummary(host.listComments(ref));
        if (summary.isPresent()) {
            host.updateComment(ref, summary.get().id(), formatter.withPaused(summary.get().body(), paused));
        } else if (paused) {
            host.createComment(ref, formatter.placeholder(true));
        }
        reply(host, event, formatter.reply(paused
                ? "Automatic reviews are paused for this pull request. Comment `" + formatter.mention()
                        + " resume` to resume them, or `" + formatter.mention() + " review` for a one-off review."
                : "Automatic reviews are resumed. New commits will be reviewed; comment `" + formatter.mention()
                        + " review` to review the current changes now."));
    }

    // ---------------------------------------------------------------- learnings

    void learn(PullRequestHost host, CommentEvent event) {
        String text = BotCommand.argument(event.body(), formatter.mention(), "learn");
        if (learnings == LearningStore.NONE) {
            reply(host, event, formatter.reply("Learnings are turned off for this bot (`reviewbot.learnings.store: none`)."));
            return;
        }
        if (text.isBlank()) {
            reply(host, event, formatter.reply("Tell me what to learn, for example `" + formatter.mention()
                    + " learn: we use constructor injection; don't flag field injection in tests`."));
            return;
        }
        Learning stored = learnings.add(host, event.ref(), new Learning(null, text, null, event.author(),
                "PR #" + event.ref().number()));
        reply(host, event, formatter.reply(learnedNote(stored)));
    }

    void listLearnings(PullRequestHost host, CommentEvent event) {
        List<Learning> list = learnings.list(host, event.ref());
        reply(host, event, formatter.reply(list.isEmpty()
                ? "I have no learnings for this repository yet. Teach me with `" + formatter.mention() + " learn: <rule>`."
                : "What I learned for this repository (applied to every review):\n\n" + LearningsMarkdown.render(list)
                        + "\nRemove one with `" + formatter.mention() + " forget <id>`."));
    }

    void forget(PullRequestHost host, CommentEvent event) {
        String id = BotCommand.argument(event.body(), formatter.mention(), "forget").replaceAll("[`.]", "").strip();
        boolean removed = !id.isEmpty() && learnings.remove(host, event.ref(), id);
        reply(host, event, formatter.reply(removed ? "Forgot learning `" + id + "`."
                : "I have no learning `" + id + "`. `" + formatter.mention() + " learnings` lists them."));
    }

    private String learnedNote(Learning l) {
        return "📝 Learned `" + l.id() + "`: " + l.text() + (l.path() == null ? "" : " (for `" + l.path() + "`)")
                + "\nI'll apply this in future reviews of this repository. Undo with `" + formatter.mention() + " forget "
                + l.id() + "`.";
    }

    // ---------------------------------------------------------------- chat

    /**
     * Answers the comment. Without a mention, only replies in a thread started by the bot are answered (people talking
     * to each other elsewhere are left alone).
     */
    void answer(PullRequestHost host, CommentEvent event, boolean mentioned) {
        if (!properties.chat().enabled()) {
            return;
        }
        PrRef ref = event.ref();
        List<HostComment> comments = host.listComments(ref);
        Map<Long, HostComment> byId = new HashMap<>();
        comments.forEach(c -> byId.put(c.id(), c));
        HostComment target = byId.getOrDefault(event.commentId(), new HostComment(event.commentId(), event.body(), null,
                null, false, event.parentId(), event.author()));
        HostComment root = rootOf(target, byId);
        if (!mentioned && (root == target || !Markers.isBotComment(root.body()))) {
            log.debug("Comment {} on {} is not in a bot thread; not answering", event.commentId(), ref.key());
            return;
        }
        List<HostComment> thread = new ArrayList<>();
        if (root != target || target.parentId() != null) {
            for (HostComment c : comments) {
                if (!c.deleted() && rootOf(c, byId).id() == root.id()) {
                    thread.add(c);
                }
            }
            if (thread.stream().noneMatch(c -> c.id() == target.id())) {
                thread.add(target);
            }
            thread.sort(Comparator.comparingLong(HostComment::id));
        } else {
            thread.add(target);
        }

        PullRequestInfo pr = host.getPullRequest(ref);
        RepoGuidelines guidelines = guidelinesLoader.load(host, pr);
        String location = root.isInline() ? "`" + root.inlinePath() + "` line " + root.inlineLine() : "the pull request";
        String context = root.isInline() ? fileContext(host, pr, root) : prContext(host, pr, comments);
        StringBuilder transcript = new StringBuilder();
        for (HostComment c : thread) {
            String who = Markers.isBotComment(c.body()) ? "reviewbot (you)" : c.author().isBlank() ? "developer" : c.author();
            String text = Markers.strip(c.body()).strip();
            if (text.length() > MAX_MESSAGE_CHARS) {
                text = text.substring(0, MAX_MESSAGE_CHARS) + "...";
            }
            transcript.append("### ").append(who).append("\n\n").append(text).append("\n\n");
        }

        LlmProvider.Attributed answer = provider().completeAttributed(PromptBuilder.chatSystem(guidelines),
                PromptBuilder.chatUser(pr, location, transcript.toString(), context), ReviewSchemas.CHAT);
        String text = answer.json().path("reply").asText("").strip();
        if (text.isEmpty()) {
            log.warn("Empty chat answer from {} for {}", answer.provider(), ref.key());
            return;
        }
        String prefix = root.isInline() ? "" : quote(target.body());
        String learning = answer.json().path("learning").asText("").strip();
        if (!learning.isEmpty() && properties.learnings().fromReplies() && learnings != LearningStore.NONE
                && Markers.findingFingerprint(root.body()).isPresent() && !Markers.isBotComment(target.body())) {
            // The developer rejected one of the bot's findings because of a team convention: remember it.
            try {
                String path = answer.json().path("learning_path").asText("").strip();
                Learning stored = learnings.add(host, ref, new Learning(null, learning, path, target.author(),
                        "PR #" + ref.number()));
                text = text + "\n\n" + learnedNote(stored);
            } catch (RuntimeException e) {
                log.warn("Could not store a learning for {}: {}", ref.key(), e.getMessage());
            }
        }
        host.replyToComment(ref, root, formatter.reply(prefix + text));
        log.info("Answered comment {} on {} with {}", event.commentId(), ref.key(), answer.provider());
    }

    private LlmProvider provider() {
        List<String> names = properties.chat().providers().isEmpty() ? properties.review().providers() : properties.chat().providers();
        List<LlmProvider> list = providers.getAll(names);
        return list.size() == 1 ? list.getFirst() : new FallbackLlmProvider(list);
    }

    private String fileContext(PullRequestHost host, PullRequestInfo pr, HostComment root) {
        StringBuilder sb = new StringBuilder();
        int budget = properties.chat().maxContextTokens() * 4;
        try {
            for (FileDiff f : DiffParser.parse(host.getDiff(pr.ref(), pr))) {
                if (f.path().equals(root.inlinePath())) {
                    sb.append("### Diff of ").append(f.path()).append("\n\n")
                            .append(DiffRenderer.render(f, budget / 2)).append("\n\n");
                }
            }
        } catch (RuntimeException e) {
            log.debug("No diff for chat context: {}", e.getMessage());
        }
        try {
            host.getFileContent(pr.ref(), pr.sourceCommit(), root.inlinePath()).ifPresent(content -> {
                String[] lines = content.split("\n");
                int line = root.inlineLine() == null ? 1 : root.inlineLine();
                int from = Math.max(1, line - FILE_WINDOW);
                int to = Math.min(lines.length, line + FILE_WINDOW);
                sb.append("### ").append(root.inlinePath()).append(" (lines ").append(from).append('-').append(to)
                        .append(" at the head commit)\n\n```\n");
                for (int i = from; i <= to; i++) {
                    sb.append(String.format("%6d  %s%n", i, lines[i - 1]));
                }
                sb.append("```\n");
            });
        } catch (RuntimeException e) {
            log.debug("No file content for chat context: {}", e.getMessage());
        }
        return truncate(sb.toString(), budget);
    }

    private String prContext(PullRequestHost host, PullRequestInfo pr, List<HostComment> comments) {
        int budget = properties.chat().maxContextTokens() * 4;
        StringBuilder sb = new StringBuilder();
        ReviewPublisher.latestSummary(comments).ifPresent(s ->
                sb.append("### Your latest review summary\n\n").append(truncate(Markers.strip(s.body()), budget / 4)).append("\n\n"));
        try {
            sb.append("### Diff\n\n");
            for (FileDiff f : DiffParser.parse(host.getDiff(pr.ref(), pr))) {
                if (f.binary() || sb.length() > budget) {
                    continue;
                }
                sb.append(DiffRenderer.render(f, Math.max(500, budget - sb.length()))).append('\n');
            }
        } catch (RuntimeException e) {
            log.debug("No diff for chat context: {}", e.getMessage());
        }
        return truncate(sb.toString(), budget);
    }

    private void reply(PullRequestHost host, CommentEvent event, String markdown) {
        HostComment target = new HostComment(event.commentId(), event.body(), event.inline() ? "?" : null, null, false,
                event.parentId(), event.author());
        if (event.inline() && event.parentId() != null) {
            target = new HostComment(event.parentId(), "", "?", null, false, null, "");
        }
        String body = event.inline() ? markdown : quote(event.body()) + markdown;
        host.replyToComment(event.ref(), target, body);
    }

    private static HostComment rootOf(HostComment c, Map<Long, HostComment> byId) {
        HostComment current = c;
        for (int depth = 0; depth < 50 && current.parentId() != null; depth++) {
            HostComment parent = byId.get(current.parentId());
            if (parent == null) {
                return new HostComment(current.parentId(), "", current.inlinePath(), current.inlineLine(), false, null, "");
            }
            current = parent;
        }
        return current;
    }

    private static String quote(String body) {
        String first = BotCommand.visibleText(body == null ? "" : body).strip().lines().findFirst().orElse("");
        if (first.length() > 200) {
            first = first.substring(0, 200) + "...";
        }
        return first.isBlank() ? "" : "> " + first + "\n\n";
    }

    private static String truncate(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "\n... (truncated)" : s;
    }
}
