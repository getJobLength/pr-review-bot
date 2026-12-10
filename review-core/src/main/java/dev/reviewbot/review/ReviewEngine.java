package dev.reviewbot.review;

import dev.reviewbot.analysis.StaticAnalysisRules;
import dev.reviewbot.analysis.StaticAnalysisStage;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.context.ContextAssembler;
import dev.reviewbot.context.RepoGuidelines;
import dev.reviewbot.context.RepoGuidelinesLoader;
import dev.reviewbot.context.ReviewContext;
import dev.reviewbot.diff.DiffParser;
import dev.reviewbot.diff.DiffRenderer;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.diff.LineValidator;
import dev.reviewbot.diff.PathFilter;
import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.llm.LlmProvider;
import dev.reviewbot.llm.UsageLedger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one review on any {@link PullRequestHost}: fetch PR and diff (only the new commits when possible), build
 * context, ask the models (summary and batched findings in parallel), validate and sort findings into inline comments,
 * nitpicks and outside-diff remarks, then publish (or return them for a dry run).
 */
public class ReviewEngine {

    private static final Logger log = LoggerFactory.getLogger(ReviewEngine.class);
    private static final int MAX_OUTSIDE_DIFF = 10;

    private final ReviewBotProperties properties;
    private final ReviewStrategies strategies;
    private final RepoGuidelinesLoader guidelinesLoader;
    private final ContextAssembler contextAssembler;
    private final ReviewPublisher publisher;
    private final ExecutorService executor;
    private final AutoResolver autoResolver;
    private final ModelRouter router;
    private StaticAnalysisStage staticAnalysis = new StaticAnalysisStage(List.of(), 0);

    public ReviewEngine(ReviewBotProperties properties, ReviewStrategies strategies,
            RepoGuidelinesLoader guidelinesLoader, ContextAssembler contextAssembler, ReviewPublisher publisher,
            ExecutorService executor) {
        this.properties = properties;
        this.strategies = strategies;
        this.guidelinesLoader = guidelinesLoader;
        this.contextAssembler = contextAssembler;
        this.publisher = publisher;
        this.executor = executor;
        this.autoResolver = new AutoResolver(properties, strategies, executor);
        this.router = new ModelRouter(properties);
    }

    /** Adds static analysis results (from report files or other analyzers) to reviews. */
    public void setStaticAnalysis(StaticAnalysisStage stage) {
        this.staticAnalysis = stage;
    }

    /**
     * Why a review runs.
     * <ul>
     * <li>{@code AUTO}: a push or a new PR. Skipped when paused, ignored, excluded by the repository's auto-review rules,
     * or when the head commit was already reviewed. Reviews only the new commits when possible.</li>
     * <li>{@code REVIEW}: someone asked for a review. Reviews the new commits, or everything if there are none.</li>
     * <li>{@code FULL}: someone asked for a full review. Reviews all changes from scratch.</li>
     * </ul>
     */
    public enum Mode { AUTO, REVIEW, FULL }

    public record Options(Mode mode, boolean dryRun) {

        /** {@code force} means a full review regardless of earlier reviews (CLI and older callers). */
        public Options(boolean force, boolean dryRun) {
            this(force ? Mode.FULL : Mode.AUTO, dryRun);
        }

        public boolean force() {
            return mode != Mode.AUTO;
        }
    }

    public ReviewOutcome run(PullRequestHost host, PrRef ref, Options options) {
        PullRequestInfo pr = host.getPullRequest(ref);
        List<HostComment> comments = host.listComments(ref);
        Optional<HostComment> summaryComment = ReviewPublisher.latestSummary(comments);
        String lastReviewed = summaryComment.flatMap(c -> Markers.summaryCommit(c.body())).orElse(null);
        boolean headReviewed = sameCommit(lastReviewed, pr.sourceCommit());

        if (options.mode() == Mode.AUTO) {
            if (summaryComment.map(c -> Markers.isPaused(c.body())).orElse(false)) {
                return skip(pr, "automatic reviews are paused on this pull request");
            }
            if (ignoredByDescription(pr)) {
                return skip(pr, "the description contains \"" + properties.review().mention() + " ignore\"");
            }
            if (headReviewed) {
                return skip(pr, "commit " + pr.sourceCommit() + " was already reviewed");
            }
        }

        RepoGuidelines guidelines = guidelinesLoader.load(host, pr);
        if (options.mode() == Mode.AUTO) {
            String reason = guidelines.autoReview().skipReason(pr.title(), pr.destinationBranch());
            if (reason != null) {
                return skip(pr, reason);
            }
        }

        List<FileDiff> allFiles = DiffParser.parse(host.getDiff(ref, pr));
        List<FileDiff> reviewFiles = allFiles;
        String scope = "all changes";
        boolean incrementalReview = false;
        if (options.mode() != Mode.FULL && properties.review().incremental() && lastReviewed != null && !headReviewed) {
            Optional<List<FileDiff>> incremental = incrementalDiff(host, ref, lastReviewed, pr.sourceCommit());
            if (incremental.isPresent()) {
                // After the target branch was merged into the PR, the range also holds the target's own changes:
                // keep only files that are part of the pull request.
                Set<String> prPaths = new HashSet<>();
                allFiles.forEach(f -> prPaths.add(f.path()));
                reviewFiles = incremental.get().stream().filter(f -> prPaths.contains(f.path())).toList();
                incrementalReview = true;
                scope = "commits " + shortHash(lastReviewed) + ".." + shortHash(pr.sourceCommit()) + " (incremental)";
            }
        }

        PathFilter filter = new PathFilter(properties.review().ignore()).with(guidelines.ignore());
        List<FileDiff> reviewable = new ArrayList<>();
        int ignored = 0;
        for (FileDiff f : reviewFiles) {
            if (filter.isIgnored(f.path()) || f.binary()) {
                ignored++;
            } else if (f.status() != FileDiff.Status.DELETED && !f.hunks().isEmpty()) {
                reviewable.add(f);
            }
        }
        log.info("Reviewing {} ({}; {} files in diff, {} reviewable, {} ignored)", pr.key(), scope, reviewFiles.size(),
                reviewable.size(), ignored);

        ReviewContext context = new ReviewContext(host, pr, allFiles, guidelines);
        List<FileBatcher.Batch> batches = FileBatcher.batch(reviewable, properties.review().maxDiffTokensPerBatch());
        int estimatedTokens = batches.stream()
                .mapToInt(b -> b.renderedDiff().length() / 4 + properties.context().maxContextTokens()).sum();
        ModelRouter.Route route = router.route(reviewable, estimatedTokens, batches.size());
        if (route.skip() != null) {
            return skip(pr, route.skip());
        }
        if (!route.label().isEmpty()) {
            log.info("{}: routed to {} ({})", pr.key(), route.providers().isEmpty()
                    ? properties.review().providers() : route.providers(), route.label());
        }
        ReviewExecutor reviewer = strategies.reviewExecutor(guidelines, route.providers());
        try (UsageLedger ledger = UsageLedger.open()) {
            return review(host, pr, options, comments, guidelines, allFiles, filter, reviewable, ignored, scope, context,
                    batches, reviewer, ledger, route.label(), incrementalReview);
        }
    }

    private ReviewOutcome review(PullRequestHost host, PullRequestInfo pr, Options options, List<HostComment> comments,
            RepoGuidelines guidelines, List<FileDiff> allFiles, PathFilter filter, List<FileDiff> reviewable, int ignored,
            String scope, ReviewContext context, List<FileBatcher.Batch> batches, ReviewExecutor reviewer,
            UsageLedger ledger, String routeLabel, boolean incrementalReview) {

        final List<FileDiff> summaryFiles = allFiles;
        CompletableFuture<PrSummary> summaryFuture = properties.summary().enabled()
                ? CompletableFuture.supplyAsync(UsageLedger.propagate(() -> summarize(pr, summaryFiles, filter)), executor)
                : CompletableFuture.completedFuture(null);

        StaticAnalysisStage.Run analysis = staticAnalysis.isEmpty() ? StaticAnalysisStage.Run.EMPTY
                : staticAnalysis.run(context, reviewable, StaticAnalysisRules.load(host, pr,
                        properties.context().guidelineFiles(), StaticAnalysisRules.defaults(
                                Severity.parse(properties.analysis().minSeverity()))));
        String system = PromptBuilder.reviewSystem(guidelines, properties.review().profile());
        List<CompletableFuture<List<Finding>>> batchFutures = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            FileBatcher.Batch batch = batches.get(i);
            int index = i + 1;
            batchFutures.add(CompletableFuture.supplyAsync(UsageLedger.propagate(() -> {
                String extra = contextAssembler.assemble(context, batch.files())
                        + analysis.contextFor(batch.files());
                String pathRules = guidelines.instructionsFor(batch.files().stream().map(FileDiff::path).toList());
                String user = PromptBuilder.reviewUser(pr, batch.renderedDiff(), extra, index, batches.size(), reviewable,
                        pathRules);
                return reviewer.review(system, user);
            }), executor));
        }

        List<Finding> raw = new ArrayList<>();
        int errors = 0;
        Throwable accessProblem = null;
        for (CompletableFuture<List<Finding>> f : batchFutures) {
            try {
                raw.addAll(f.join());
            } catch (CompletionException e) {
                errors++;
                if (accessProblem == null && dev.reviewbot.llm.LlmException.isAccessProblem(e)) {
                    accessProblem = e.getCause() == null ? e : e.getCause();
                }
                log.error("Review batch failed for {}: {}", pr.key(), e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
            }
        }

        // Tool results the model did not report itself become findings, attributed to the tool.
        StaticAnalysisStage.Merged analyzed = analysis.merge(raw);
        raw.addAll(analyzed.findings());

        PrSummary summary = null;
        String summaryError = null;
        try {
            summary = summaryFuture.join();
        } catch (CompletionException e) {
            summaryError = e.getCause() == null ? e.getMessage() : e.getCause().getMessage();
            log.error("Summary failed for {}: {}", pr.key(), summaryError);
            if (accessProblem == null && dev.reviewbot.llm.LlmException.isAccessProblem(e)) {
                accessProblem = e.getCause() == null ? e : e.getCause();
            }
        }
        if (accessProblem != null && errors == batches.size() && summary == null) {
            // Nothing came back and the provider refused the account: post nothing rather than an empty "incomplete"
            // review. If another provider (summary, routing) still produced something, the partial review is posted.
            throw new ModelAccessException(accessProblem.getMessage(), accessProblem);
        }

        Selection selection = select(raw, reviewable,
                allFiles.stream().filter(f -> !filter.isIgnored(f.path()) && !f.binary()).toList());
        ReviewOutcome outcome = new ReviewOutcome(pr, summary, summaryError, selection.inline(), List.of(),
                selection.dropped(), ignored, errors, properties.review().minSeverity(), reviewer.describe(), null,
                selection.nitpicks(), selection.outsideDiff(), scope, reviewable.size());

        outcome = outcome.withAnalysis(analyzed.report());
        if (options.dryRun()) {
            return outcome.withCost(CostReport.of(ledger.entries(), properties.cost(), routeLabel));
        }
        if (incrementalReview) {
            // Earlier comments on files the new commits touched: resolve the ones that are now fixed.
            try {
                outcome = outcome.withAutoResolved(autoResolver.run(host, new PrRef(pr.owner(), pr.repo(), pr.number()), pr,
                        comments, reviewable));
            } catch (RuntimeException e) {
                log.warn("Auto-resolve failed for {}: {}", pr.key(), e.getMessage());
            }
        }
        // After auto-resolve, so the cost includes its fix checks.
        outcome = outcome.withCost(CostReport.of(ledger.entries(), properties.cost(), routeLabel));
        if (errors > 0 && errors == batches.size() && summary == null) {
            throw new IllegalStateException("Review of " + pr.key() + " failed completely; nothing posted");
        }
        return publisher.publish(host, outcome, comments).outcome();
    }

    /** Regenerates only the summary and writes it into the PR description ({@code @reviewbot summary}). */
    public PrSummary regenerateSummary(PullRequestHost host, PrRef ref) {
        PullRequestInfo pr = host.getPullRequest(ref);
        RepoGuidelines guidelines = guidelinesLoader.load(host, pr);
        PathFilter filter = new PathFilter(properties.review().ignore()).with(guidelines.ignore());
        PrSummary summary = summarize(pr, DiffParser.parse(host.getDiff(ref, pr)), filter);
        publisher.publishDescription(host, pr, summary);
        return summary;
    }

    private static ReviewOutcome skip(PullRequestInfo pr, String reason) {
        log.info("{}: skipping review, {}", pr.key(), reason);
        return ReviewOutcome.skipped(pr, reason);
    }

    private boolean ignoredByDescription(PullRequestInfo pr) {
        // Quoted text and code (for example a PR that documents the "@reviewbot ignore" feature) do not count.
        String description = BotCommand.visibleText(CommentFormatter.withoutDescriptionSection(pr.description()))
                .toLowerCase(Locale.ROOT);
        return description.contains(properties.review().mention().toLowerCase(Locale.ROOT) + " ignore");
    }

    private Optional<List<FileDiff>> incrementalDiff(PullRequestHost host, PrRef ref, String from, String to) {
        try {
            return host.getIncrementalDiff(ref, from, to).map(DiffParser::parse);
        } catch (RuntimeException e) {
            log.info("Incremental diff {}..{} for {} unavailable ({}); reviewing all changes", shortHash(from),
                    shortHash(to), ref.key(), e.getMessage());
            return Optional.empty();
        }
    }

    /** Findings sorted into inline comments, nitpicks and remarks outside the diff. */
    record Selection(List<Finding> inline, List<Finding> nitpicks, List<Finding> outsideDiff, int dropped) {}

    /** Line validation, deduplication, severity thresholds, ordering and caps. */
    Selection select(List<Finding> raw, List<FileDiff> reviewable, List<FileDiff> allFiles) {
        ReviewBotProperties.Review review = properties.review();
        LineValidator validator = new LineValidator(reviewable, review.lineSnapDistance());
        // Inline comments must also be on lines the pull request changes (an incremental range can contain lines
        // from a merge of the target branch, which GitHub refuses to comment on).
        LineValidator prLines = new LineValidator(allFiles, 0);
        Set<String> prPaths = new HashSet<>();
        allFiles.forEach(f -> prPaths.add(f.path()));
        reviewable.forEach(f -> prPaths.add(f.path()));
        Severity min = review.minSeverity();
        Severity inlineMin = review.inlineMinSeverity().atLeast(min) ? review.inlineMinSeverity() : min;

        Map<String, Finding> unique = new LinkedHashMap<>();
        Map<String, Finding> outside = new LinkedHashMap<>();
        for (Finding f : raw) {
            if (!f.severity().atLeast(min)) {
                continue;
            }
            Optional<Finding> valid = validator.validate(f);
            if (valid.isEmpty()) {
                if (f.severity().atLeast(inlineMin) && prPaths.contains(f.path())) {
                    outside.putIfAbsent(f.fingerprint(), f);
                }
                continue;
            }
            Finding v = valid.get();
            if (prLines.validate(v).filter(p -> p.line() == v.line()).isEmpty()) {
                continue;
            }
            String key = v.path() + ":" + v.line() + ":" + v.fingerprint();
            unique.merge(key, v, (a, b) -> a.severity().ordinal() <= b.severity().ordinal() ? a : b);
        }
        Comparator<Finding> order = Comparator.comparing(Finding::severity).thenComparing(Finding::path)
                .thenComparingInt(Finding::line);
        List<Finding> sorted = unique.values().stream().sorted(order).toList();
        List<Finding> inline = sorted.stream().filter(f -> f.severity().atLeast(inlineMin))
                .limit(Math.max(0, review.maxComments())).toList();
        List<Finding> nitpicks = sorted.stream().filter(f -> !f.severity().atLeast(inlineMin))
                .limit(Math.max(0, review.maxNitpicks())).toList();
        List<Finding> outsideDiff = outside.values().stream().sorted(order).limit(MAX_OUTSIDE_DIFF).toList();
        int dropped = raw.size() - inline.size() - nitpicks.size() - outsideDiff.size();
        return new Selection(inline, nitpicks, outsideDiff, Math.max(0, dropped));
    }

    /** All findings that survive validation (inline and nitpicks), for callers that do not need the split. */
    List<Finding> selectFindings(List<Finding> raw, List<FileDiff> reviewable) {
        Selection s = select(raw, reviewable, reviewable);
        List<Finding> all = new ArrayList<>(s.inline());
        all.addAll(s.nitpicks());
        return all;
    }

    private PrSummary summarize(PullRequestInfo pr, List<FileDiff> files, PathFilter filter) {
        LlmProvider provider = strategies.summaryProvider();
        int maxChars = properties.summary().maxDiffTokens() * 4;
        StringBuilder diff = new StringBuilder();
        for (FileDiff f : files) {
            if (filter.isIgnored(f.path()) || f.binary()) {
                continue;
            }
            String rendered = DiffRenderer.render(f, Math.max(500, maxChars - diff.length())) + "\n";
            if (diff.length() + rendered.length() > maxChars) {
                diff.append("... (remaining files omitted to fit the summary budget)\n");
                break;
            }
            diff.append(rendered);
        }
        LlmProvider.Attributed answer = provider.completeAttributed(PromptBuilder.summarySystem(),
                PromptBuilder.summaryUser(pr, files, diff.toString()), ReviewSchemas.SUMMARY);
        PrSummary summary = FindingParser.parseSummary(answer.json(), answer.provider());
        if (!properties.summary().sequenceDiagrams() && !summary.sequenceDiagram().isBlank()) {
            summary = new PrSummary(summary.overview(), summary.walkthrough(), summary.risk(), summary.riskRationale(),
                    summary.model(), summary.highlights(), "", summary.effort(), summary.effortMinutes());
        }
        return summary;
    }

    static boolean sameCommit(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) {
            return false;
        }
        return a.startsWith(b) || b.startsWith(a);
    }

    static String shortHash(String h) {
        return h == null ? "" : h.length() > 12 ? h.substring(0, 12) : h;
    }
}
