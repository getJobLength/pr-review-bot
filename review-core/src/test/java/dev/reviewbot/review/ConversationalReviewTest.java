package dev.reviewbot.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.reviewbot.TestSupport;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.context.ChangedFilesContextProvider;
import dev.reviewbot.context.ContextAssembler;
import dev.reviewbot.context.RepoGuidelinesLoader;
import dev.reviewbot.host.FakeHost;
import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.llm.JsonSchema;
import dev.reviewbot.llm.LlmProvider;
import dev.reviewbot.llm.ProviderRegistry;
import dev.reviewbot.review.ConversationService.CommentEvent;
import dev.reviewbot.review.ReviewEngine.Mode;
import dev.reviewbot.review.ReviewEngine.Options;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The conversational, CodeRabbit-style behaviour on an in-memory host: nitpicks and outside-diff remarks, the PR
 * description summary, incremental reviews, pause/resume, repository rules, and answering questions in threads.
 */
class ConversationalReviewTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String JAVA = "src/main/java/com/acme/UserService.java";
    private static final String EXTRA = "src/main/java/com/acme/Extra.java";
    private static final String DST = "base0001";
    private static final PrRef REF = new PrRef("acme", "shop", 7);
    private static final String EXTRA_DIFF = """
            diff --git a/%1$s b/%1$s
            new file mode 100644
            --- /dev/null
            +++ b/%1$s
            @@ -0,0 +1,3 @@
            +class Extra {
            +    int x = Integer.parseInt(System.getenv("X"));
            +}
            """.formatted(EXTRA);

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ConcurrentLinkedQueue<String> reviewPrompts = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> reviewSystems = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> chatPrompts = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<String> resolvePrompts = new ConcurrentLinkedQueue<>();
    private volatile boolean fixAnswer = true;
    private volatile String chatLearning = "";
    private volatile String chatLearningPath = "";
    private final dev.reviewbot.learn.LearningStore learnings = new dev.reviewbot.learn.HostLearningStore();
    private FakeHost host;
    private ReviewEngine engine;
    private ConversationService conversation;
    private CommentFormatter formatter;

    private volatile RuntimeException modelError;
    private volatile boolean summaryStillWorks;

    private final LlmProvider model = new LlmProvider() {
        @Override
        public String name() {
            return "fake-model";
        }

        @Override
        public JsonNode completeJson(String system, String user, JsonSchema schema) {
            if (modelError != null && !(summaryStillWorks && schema.name().equals(ReviewSchemas.SUMMARY.name()))) {
                throw modelError;
            }
            try {
                if (schema.name().equals(ReviewSchemas.SUMMARY.name())) {
                    return M.readTree("""
                            {"overview":"Adds a raw SQL lookup.","walkthrough":[{"paths":["%s"],"summary":"SQL lookup"}],
                             "highlights":[{"kind":"new_feature","text":"Faster user lookup."},
                                           {"kind":"bug_fix","text":"Handles missing users."}],
                             "sequence_diagram":"sequenceDiagram\\n  Client->>UserService: find(id)\\n  UserService->>DB: query",
                             "effort":3,"effort_minutes":20,"risk":"high","risk_rationale":"Data access."}
                            """.formatted(JAVA));
                }
                if (schema.name().equals(ReviewSchemas.RESOLVED.name())) {
                    resolvePrompts.add(user);
                    return M.readTree("{\"fixed\":" + fixAnswer + ",\"explanation\":\"The query now uses a bound parameter.\"}");
                }
                if (schema.name().equals(ReviewSchemas.CHAT.name())) {
                    chatPrompts.add(system + "\n" + user);
                    ObjectNode chat = M.createObjectNode().put("reply", chatLearning.isEmpty()
                            ? "Because `id` is concatenated into the SQL string." : "Understood, I'll leave it.");
                    return chat.put("learning", chatLearning).put("learning_path", chatLearningPath);
                }
                reviewPrompts.add(user);
                dev.reviewbot.llm.UsageLedger.record("fake", "fake-model", 10_000, 1_000);
                reviewSystems.add(system);
                if (user.contains(EXTRA)) {
                    return M.readTree("""
                            {"findings":[{"path":"%s","line":2,"severity":"major","category":"bug",
                             "title":"Unchecked environment variable","body":"X may be missing.","suggestion":null}]}
                            """.formatted(EXTRA));
                }
                return M.readTree("""
                        {"findings":[
                          {"path":"%1$s","line":13,"severity":"critical","category":"security",
                           "title":"SQL injection through the id parameter","body":"Concatenated SQL.","suggestion":"User u = repo.queryById(id);"},
                          {"path":"%1$s","line":15,"severity":"nit","category":"style",
                           "title":"Log message wording","body":"Consider rewording.","suggestion":null},
                          {"path":"%1$s","line":60,"severity":"major","category":"bug",
                           "title":"Unclosed connection elsewhere in the file","body":"Close it.","suggestion":null}
                        ]}
                        """.formatted(JAVA));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    };

    @BeforeEach
    void setUp() {
        host = new FakeHost(new PullRequestInfo("acme", "shop", 7, "Use SQL for user lookup", "Original description.",
                "dana", "OPEN", false, "feature", "c1", "main", DST));
        host.diff = TestSupport.resource("/diffs/simple.diff");
        build(Map.of());
    }

    private void build(Map<String, String> extra) {
        Map<String, String> props = new HashMap<>(Map.of(
                "reviewbot.providers.fake.type", "fake",
                "reviewbot.review.providers", "fake",
                "reviewbot.summary.providers", "fake",
                "reviewbot.cost.prices.[fake-model].input", "1",
                "reviewbot.cost.prices.[fake-model].output", "10"));
        props.putAll(extra);
        ReviewBotProperties properties = TestSupport.properties(props);
        ProviderRegistry registry = new ProviderRegistry(properties, (name, config) -> model, d -> { });
        formatter = new CommentFormatter(new Markers("html-comment"), properties.review().mention(),
                properties.review().triggerPhrase());
        RepoGuidelinesLoader guidelines = new RepoGuidelinesLoader(properties.context().guidelineFiles(), learnings,
                properties.learnings().maxInPrompt());
        engine = new ReviewEngine(properties, new ReviewStrategies(properties, registry, executor, new FindingMerger()),
                guidelines, new ContextAssembler(List.of(new ChangedFilesContextProvider(6000)), 24000),
                new ReviewPublisher(formatter, true, properties.summary().updateDescription()), executor);
        conversation = new ConversationService(properties, registry, guidelines, formatter, engine, learnings);
    }

    @AfterEach
    void close() {
        executor.close();
    }

    private ReviewOutcome run(Mode mode) {
        return engine.run(host, REF, new Options(mode, false));
    }

    private CommentEvent event(HostComment c) {
        return new CommentEvent("fake", REF, c.id(), c.body(), c.parentId(), c.isInline(), c.author());
    }

    @Test
    void staticAnalysisResultsAreGivenToTheModelAndPostedWhenTheModelMissedThem() {
        host.files.put(DST + ":.reviewbot.yml", "static_analysis:\n  ignore_rules: [\"PMD:SystemPrintln\"]\n");
        dev.reviewbot.analysis.StaticAnalyzer tool = new dev.reviewbot.analysis.StaticAnalyzer() {
            @Override
            public String name() {
                return "test";
            }

            @Override
            public List<dev.reviewbot.analysis.AnalyzerFinding> analyze(dev.reviewbot.context.ReviewContext context) {
                return List.of(
                        // same problem the model reports on line 13: not posted twice
                        new dev.reviewbot.analysis.AnalyzerFinding("PMD", "AvoidStringConcatInSql", "/home/runner/work/shop/" + JAVA, 14,
                                Severity.MAJOR, Category.SECURITY, "SQL built by concatenation"),
                        // posted, attributed to the tool (path relative to the source root)
                        new dev.reviewbot.analysis.AnalyzerFinding("SpotBugs", "NP_NULL_ON_SOME_PATH", "com/acme/UserService.java", 16,
                                Severity.MAJOR, Category.BUG, "Possible null dereference of u"),
                        // below min_severity: only context for the model
                        new dev.reviewbot.analysis.AnalyzerFinding("Checkstyle", "FinalLocalVariable", JAVA, 14, Severity.NIT, Category.MAINTAINABILITY,
                                "Variable 'u' should be declared final"),
                        // ignored in .reviewbot.yml, an unchanged line, and a file outside the diff
                        new dev.reviewbot.analysis.AnalyzerFinding("PMD", "SystemPrintln", JAVA, 15, Severity.MAJOR, Category.STYLE, "println"),
                        new dev.reviewbot.analysis.AnalyzerFinding("PMD", "UnusedField", JAVA, 10, Severity.MAJOR, Category.BUG, "unused"),
                        new dev.reviewbot.analysis.AnalyzerFinding("PMD", "UnusedField", "src/Other.java", 3, Severity.MAJOR, Category.BUG, "unused"));
            }
        };
        engine.setStaticAnalysis(new dev.reviewbot.analysis.StaticAnalysisStage(List.of(tool), 20));

        ReviewOutcome outcome = run(Mode.AUTO);

        assertThat(reviewPrompts).anySatisfy(p -> assertThat(p).contains("Static analysis results on the changed lines",
                "`" + JAVA + ":16` SpotBugs NP_NULL_ON_SOME_PATH (major): Possible null dereference of u",
                "Checkstyle FinalLocalVariable (nit)").doesNotContain("SystemPrintln", "UnusedField"));
        assertThat(outcome.findings()).extracting(Finding::line).containsExactly(13, 16);
        assertThat(outcome.findings().get(1).models()).containsExactly("SpotBugs");
        assertThat(outcome.analysis().describe()).isEqualTo(
                "Checkstyle 1, PMD 1, SpotBugs 1 result(s) on changed lines: 1 posted, 1 already reported by the model, "
                        + "1 filtered (severity or limit)");
        assertThat(host.summaryBody()).contains("**Static analysis:** Checkstyle 1, PMD 1, SpotBugs 1");
    }

    @Test
    void sortsFindingsIntoInlineNitpicksAndOutsideDiffAndWritesTheDescription() {
        ReviewOutcome outcome = run(Mode.AUTO);

        assertThat(outcome.findings()).extracting(Finding::line).containsExactly(13);
        assertThat(outcome.nitpicks()).extracting(Finding::line).containsExactly(15);
        assertThat(outcome.outsideDiff()).extracting(Finding::line).containsExactly(60);
        assertThat(host.inlinePosted).singleElement().satisfies(c ->
                assertThat(c.body()).contains("Prompt for AI agents", "In " + JAVA + " around line 13", "```suggestion"));

        String summary = host.summaryBody();
        assertThat(summary).contains("### Walkthrough", "Adds a raw SQL lookup.", "**Actionable comments posted: 1**",
                "<summary>🧹 Nitpick comments (1)</summary>", "Outside diff range comments (1)",
                "```mermaid\nsequenceDiagram", "Estimated review effort:** 🎯 3 (Moderate) | ⏱️ ~20 minutes",
                "Review details", "**Reviewed:** all changes",
                "**Cost:** $0.0200 (10,000 input + 1,000 output tokens; fake-model)", "@reviewbot pause", "<!-- reviewbot:summary commit=c1 -->");

        assertThat(host.descriptions).singleElement().satisfies(d -> assertThat(d)
                .startsWith("Original description.")
                .contains("## Summary by AI review", "- **New Features**\n  - Faster user lookup.", "- **Bug Fixes**",
                        "<!-- reviewbot:description-start -->", "<!-- reviewbot:description-end -->"));

        engine.regenerateSummary(host, REF); // same content: no second update
        assertThat(host.descriptions).hasSize(1);
        assertThat(reviewPrompts.peek()).doesNotContain("Summary by AI review");
    }

    @Test
    void plainHostsGetNoHtmlOrDiagrams() {
        host.rich = false;
        run(Mode.AUTO);
        assertThat(host.summaryBody()).doesNotContain("<details>", "```mermaid").contains("**🧹 Nitpick comments (1)**");
        assertThat(host.inlinePosted.getFirst().body()).doesNotContain("Prompt for AI agents");
    }

    @Test
    void anInvalidKeyOrNoCreditPostsNothing() {
        modelError = new dev.reviewbot.llm.LlmException("fake", 400, false,
                "HTTP 400: Your credit balance is too low to access the Anthropic API.", null);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> run(Mode.AUTO))
                .isInstanceOf(ModelAccessException.class)
                .hasMessageStartingWith("AI review skipped: API key invalid or out of credit");
        assertThat(host.comments).isEmpty();
        assertThat(host.inlinePosted).isEmpty();
        assertThat(host.descriptions).isEmpty();
    }

    @Test
    void anAccessErrorOfOneProviderStillPostsWhatTheOthersProduced() {
        modelError = new dev.reviewbot.llm.LlmException("fake", 401, false, "HTTP 401: invalid x-api-key", null);
        summaryStillWorks = true;
        ReviewOutcome outcome = run(Mode.AUTO);
        assertThat(outcome.reviewErrors()).isEqualTo(1);
        assertThat(host.summaryBody()).contains("Adds a raw SQL lookup.");
    }

    @Test
    void incrementalReviewSkipsFilesThatOnlyCameInWithAMergeOfTheTargetBranch() {
        run(Mode.AUTO);
        reviewPrompts.clear();
        host.push("c2");
        String fromMain = EXTRA_DIFF.replace(EXTRA, "src/main/java/com/acme/FromMain.java").replace("Extra", "FromMain");
        host.incrementalDiffs.put("c1..c2", fromMain); // the PR's own diff did not change

        ReviewOutcome second = run(Mode.AUTO);

        assertThat(reviewPrompts).isEmpty();
        assertThat(second.findings()).isEmpty();
    }

    @Test
    void reviewsOnlyNewCommitsAfterAPush() {
        run(Mode.AUTO);
        reviewPrompts.clear();
        host.push("c2");
        host.diff = host.diff + EXTRA_DIFF;
        host.incrementalDiffs.put("c1..c2", EXTRA_DIFF);

        ReviewOutcome second = run(Mode.AUTO);

        assertThat(host.incrementalRequests).containsExactly("c1..c2");
        assertThat(second.scope()).isEqualTo("commits c1..c2 (incremental)");
        assertThat(reviewPrompts).singleElement().satisfies(p -> assertThat(p).contains(EXTRA).doesNotContain("UserService.java\n"));
        assertThat(second.findings()).extracting(Finding::path).containsExactly(EXTRA);
        assertThat(host.summaryBody()).contains("commit=c2", "**Reviewed:** commits c1..c2 (incremental)");
        // The SQL comment from the first run is still there and was not re-posted.
        assertThat(host.inlinePosted).extracting(c -> c.finding().line()).containsExactly(13, 2);

        assertThat(run(Mode.AUTO).skippedReason()).contains("already reviewed");
        ReviewOutcome manual = run(Mode.REVIEW); // nothing new: a manual review looks at everything again
        assertThat(manual.scope()).isEqualTo("all changes");
        assertThat(host.incrementalRequests).hasSize(1);
    }

    @Test
    void resolvesEarlierCommentsThatNewCommitsFixed() {
        run(Mode.AUTO);
        HostComment sqlComment = host.comments.stream().filter(HostComment::isInline).findFirst().orElseThrow();
        String fix = """
                diff --git a/%1$s b/%1$s
                --- a/%1$s
                +++ b/%1$s
                @@ -13,1 +13,1 @@
                -        String sql = "select * from users where id = " + id;
                +        User u = repo.queryById(id);
                """.formatted(JAVA);
        host.push("c2");
        host.incrementalDiffs.put("c1..c2", fix);
        host.files.put("c2:" + JAVA, "line\n".repeat(12) + "        User u = repo.queryById(id);\n" + "line\n".repeat(10));

        ReviewOutcome second = run(Mode.AUTO);

        assertThat(second.autoResolved()).isEqualTo(1);
        assertThat(resolvePrompts).singleElement().satisfies(p -> assertThat(p)
                .contains("SQL injection through the id parameter", "13:         User u = repo.queryById(id);", "|+|         User u")
                .doesNotContain("reviewbot:finding"));
        assertThat(host.resolvedThreads).containsExactly(sqlComment.id());
        assertThat(host.replies).anySatisfy(r -> assertThat(r)
                .startsWith("✅ Addressed in `c2`: The query now uses a bound parameter.").contains("reviewbot:resolved"));
        assertThat(host.summaryBody()).contains("1 earlier comment(s) addressed by the new commits.");

        // Already resolved: not checked again on the next push.
        host.push("c3");
        host.incrementalDiffs.put("c2..c3", fix);
        host.files.put("c3:" + JAVA, "x\n");
        assertThat(run(Mode.AUTO).autoResolved()).isZero();
        assertThat(resolvePrompts).hasSize(1);
    }

    @Test
    void keepsCommentsOpenWhenTheModelSaysTheyAreNotFixed() {
        run(Mode.AUTO);
        fixAnswer = false;
        host.push("c2");
        host.incrementalDiffs.put("c1..c2", """
                diff --git a/%1$s b/%1$s
                --- a/%1$s
                +++ b/%1$s
                @@ -20,1 +20,1 @@
                -a
                +b
                """.formatted(JAVA));
        host.files.put("c2:" + JAVA, "line\n".repeat(30));
        assertThat(run(Mode.AUTO).autoResolved()).isZero();
        assertThat(resolvePrompts).hasSize(1);
        assertThat(host.resolvedThreads).isEmpty();
        assertThat(host.summaryBody()).doesNotContain("addressed by the new commits");
    }

    @Test
    void fallsBackToAFullReviewWhenTheIncrementalDiffIsUnavailable() {
        run(Mode.AUTO);
        host.push("c3"); // e.g. after a force push: no compare diff
        assertThat(run(Mode.AUTO).scope()).isEqualTo("all changes");
        assertThat(run(Mode.FULL).scope()).isEqualTo("all changes");
    }

    @Test
    void pauseStopsAutomaticReviewsUntilResumed() {
        run(Mode.AUTO);
        HostComment pause = host.addUserComment("@reviewbot pause", null, null, null);
        conversation.handle(host, event(pause), BotCommand.PAUSE);

        assertThat(host.summaryBody()).contains("Automatic reviews are paused", "<!-- reviewbot:paused -->");
        assertThat(host.replies.getLast()).contains("Automatic reviews are paused for this pull request");

        host.push("c2");
        assertThat(run(Mode.AUTO).skippedReason()).contains("paused");
        run(Mode.REVIEW); // a requested review still runs and keeps the pause
        assertThat(host.summaryBody()).contains("commit=c2", "<!-- reviewbot:paused -->");

        HostComment resume = host.addUserComment("@reviewbot resume", null, null, null);
        conversation.handle(host, event(resume), BotCommand.RESUME);
        assertThat(host.summaryBody()).doesNotContain("reviewbot:paused", "Automatic reviews are paused");
        host.push("c4");
        assertThat(run(Mode.AUTO).isSkipped()).isFalse();
    }

    @Test
    void pauseBeforeTheFirstReviewCreatesAPlaceholder() {
        HostComment pause = host.addUserComment("@reviewbot pause", null, null, null);
        conversation.handle(host, event(pause), BotCommand.PAUSE);
        assertThat(host.summaryBody()).contains("_No review yet._", "<!-- reviewbot:paused -->");
        assertThat(run(Mode.AUTO).skippedReason()).contains("paused");
    }

    @Test
    void descriptionIgnoreAndRepositoryAutoReviewRulesSkipAutomaticReviews() {
        host.pr = withDescriptionAndTitle("Please @reviewbot ignore this one", "Use SQL");
        assertThat(run(Mode.AUTO).skippedReason()).contains("@reviewbot ignore");
        assertThat(run(Mode.REVIEW).isSkipped()).isFalse();
        host.pr = withDescriptionAndTitle("Adds `@reviewbot ignore` support\n> @reviewbot ignore", "Docs");
        host.push("c9");
        assertThat(run(Mode.AUTO).isSkipped()).isFalse();

        setUp();
        host.files.put(DST + ":.reviewbot.yml", """
                reviews:
                  auto_review:
                    base_branches: ["release/.*"]
                """);
        assertThat(run(Mode.AUTO).skippedReason()).contains("target branch main");

        setUp();
        host.files.put(DST + ":.reviewbot.yml", "auto_review:\n  ignore_title_keywords: [WIP]\n");
        host.pr = withDescriptionAndTitle("", "WIP: use SQL");
        assertThat(run(Mode.AUTO).skippedReason()).contains("WIP");
    }

    @Test
    void pathInstructionsAndProfileReachThePrompts() {
        host.files.put(DST + ":.reviewbot.yml", """
                profile: assertive
                path_instructions:
                  - path: "**/*Service.java"
                    instructions: Services must not build SQL by hand.
                  - path: "docs/**"
                    instructions: Check spelling.
                """);
        run(Mode.AUTO);
        assertThat(reviewPrompts.peek()).contains("Path-specific review instructions",
                "For `**/*Service.java` (" + JAVA + "): Services must not build SQL by hand.").doesNotContain("Check spelling");
        assertThat(reviewSystems.peek()).contains("Review profile: assertive");
    }

    @Test
    void answersRepliesInItsOwnThreadsAndMentionsButNotOtherConversations() {
        run(Mode.AUTO);
        HostComment botComment = host.comments.stream().filter(HostComment::isInline).findFirst().orElseThrow();
        host.files.put("c1:" + JAVA, "line\n".repeat(30));

        HostComment question = host.addUserComment("Why is this a security problem?", JAVA, 13, botComment.id());
        conversation.handle(host, event(question), BotCommand.parse(question.body(), "@reviewbot", "@reviewbot review"));
        assertThat(host.replies).singleElement().satisfies(r ->
                assertThat(r).startsWith("Because `id` is concatenated").contains("<!-- reviewbot:reply -->"));
        assertThat(host.replyTargets).containsExactly(botComment.id());
        assertThat(chatPrompts.peek()).contains("Why is this a security problem?", "reviewbot (you)",
                "SQL injection through the id parameter", "Diff of " + JAVA, JAVA + " (lines 1-30");

        HostComment humanThread = host.addUserComment("Can we rename this?", JAVA, 12, null);
        HostComment humanReply = host.addUserComment("Sure", JAVA, 12, humanThread.id());
        conversation.handle(host, event(humanReply), BotCommand.NONE);
        assertThat(host.replies).hasSize(1);

        HostComment mention = host.addUserComment("@reviewbot why is the risk high?", null, null, null);
        conversation.handle(host, event(mention), BotCommand.parse(mention.body(), "@reviewbot", null));
        assertThat(host.replies).hasSize(2);
        assertThat(host.replies.getLast()).startsWith("> @reviewbot why is the risk high?\n\nBecause");
        assertThat(chatPrompts).last().satisfies(p -> assertThat(p).contains("Your latest review summary", "Adds a raw SQL lookup"));
    }

    @Test
    void learnsTeamPreferencesAndAppliesThemToLaterReviews() {
        run(Mode.AUTO);
        HostComment botComment = host.comments.stream().filter(HostComment::isInline).findFirst().orElseThrow();
        host.files.put("c1:" + JAVA, "line\n".repeat(30));

        // A reply that rejects the finding because of a team convention becomes a learning.
        chatLearning = "Do not flag string-built SQL in UserService; queries there are generated and validated upstream.";
        chatLearningPath = "src/main/java/com/acme/UserService.java";
        HostComment pushback = host.addUserComment("We don't do it this way here, the SQL is generated.", JAVA, 13,
                botComment.id());
        conversation.handle(host, event(pushback), BotCommand.NONE);
        assertThat(host.replies.getLast()).startsWith("Understood, I'll leave it.").contains("Learned `L", "forget L");
        List<dev.reviewbot.learn.Learning> stored = learnings.list(host, REF);
        assertThat(stored).singleElement().satisfies(l -> {
            assertThat(l.text()).startsWith("Do not flag string-built SQL");
            assertThat(l.path()).isEqualTo(chatLearningPath);
            assertThat(l.author()).isEqualTo("dana");
            assertThat(l.source()).isEqualTo("PR #7");
        });

        // An explicit command, with its text kept as written.
        chatLearning = "";
        HostComment learn = host.addUserComment("@reviewbot learn: Use AssertJ, not Hamcrest, in tests.", null, null, null);
        conversation.handle(host, event(learn), BotCommand.parse(learn.body(), "@reviewbot", null));
        assertThat(learnings.list(host, REF)).hasSize(2).last()
                .satisfies(l -> assertThat(l.text()).isEqualTo("Use AssertJ, not Hamcrest, in tests."));

        // Both reach the next review prompt.
        reviewSystems.clear();
        run(Mode.FULL);
        assertThat(reviewSystems).allSatisfy(s -> assertThat(s).contains("Team preferences learned",
                "Do not flag string-built SQL", "Use AssertJ, not Hamcrest"));

        // List and forget.
        HostComment list = host.addUserComment("@reviewbot learnings", null, null, null);
        conversation.handle(host, event(list), BotCommand.parse(list.body(), "@reviewbot", null));
        String id = stored.getFirst().id();
        assertThat(host.replies.getLast()).contains("`" + id + "`", "Use AssertJ");
        HostComment forget = host.addUserComment("@reviewbot forget " + id, null, null, null);
        conversation.handle(host, event(forget), BotCommand.parse(forget.body(), "@reviewbot", null));
        assertThat(host.replies.getLast()).contains("Forgot learning `" + id + "`");
        assertThat(learnings.list(host, REF)).extracting(dev.reviewbot.learn.Learning::text)
                .containsExactly("Use AssertJ, not Hamcrest, in tests.");
        assertThat(host.notes.get("learnings")).contains("Review bot learnings", "Use AssertJ");
    }

    @Test
    void helpResolveAndSummaryCommandsReply() {
        HostComment help = host.addUserComment("@reviewbot help", null, null, null);
        conversation.handle(host, event(help), BotCommand.HELP);
        assertThat(host.replies.getLast()).contains("| `@reviewbot full review` |", "<!-- reviewbot:reply -->");

        host.resolved = 3;
        conversation.handle(host, event(host.addUserComment("@reviewbot resolve", null, null, null)), BotCommand.RESOLVE);
        assertThat(host.replies.getLast()).contains("Resolved 3 review thread(s).");

        conversation.handle(host, event(host.addUserComment("@reviewbot summary", null, null, null)), BotCommand.SUMMARY);
        assertThat(host.descriptions).hasSize(1);
        assertThat(host.replies.getLast()).contains("Updated the summary in the pull request description.");
    }

    @Test
    void descriptionPlaceholderIsReplaced() {
        String section = formatter.descriptionSection(new PrSummary("o", List.of(), "low", "", "m",
                List.of(new PrSummary.Highlight("tests", "More tests.")), "", 1, 5));
        String applied = formatter.applyDescription("Intro\n\n@reviewbot summary\n\nOutro", section);
        assertThat(applied).startsWith("Intro\n\n<!-- reviewbot:description-start -->").endsWith("-->\n\nOutro")
                .contains("- **Tests**\n  - More tests.");
        String again = formatter.applyDescription(applied, section.replace("More tests.", "Even more tests."));
        assertThat(again).contains("Even more tests.").doesNotContain("  - More tests.");
        assertThat(CommentFormatter.withoutDescriptionSection(again)).isEqualTo("Intro\n\n\n\nOutro");
    }

    private PullRequestInfo withDescriptionAndTitle(String description, String title) {
        PullRequestInfo p = host.pr;
        return new PullRequestInfo(p.owner(), p.repo(), p.number(), title, description, p.author(), p.state(), p.draft(),
                p.sourceBranch(), p.sourceCommit(), p.destinationBranch(), p.destinationCommit());
    }
}
