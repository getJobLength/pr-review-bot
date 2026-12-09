package dev.reviewbot.review;

import dev.reviewbot.bitbucket.BitbucketClient;
import dev.reviewbot.bitbucket.PrComment;
import dev.reviewbot.bitbucket.PullRequestInfo;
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
import dev.reviewbot.llm.LlmProvider;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs one review: fetch PR and diff, build context, ask the models (summary and batched findings in parallel),
 * validate and filter findings, then publish (or return them for a dry run).
 */
public class ReviewEngine {

    private static final Logger log = LoggerFactory.getLogger(ReviewEngine.class);

    private final BitbucketClient bitbucket;
    private final ReviewBotProperties properties;
    private final ReviewStrategies strategies;
    private final RepoGuidelinesLoader guidelinesLoader;
    private final ContextAssembler contextAssembler;
    private final ReviewPublisher publisher;
    private final ExecutorService executor;

    public ReviewEngine(BitbucketClient bitbucket, ReviewBotProperties properties, ReviewStrategies strategies,
            RepoGuidelinesLoader guidelinesLoader, ContextAssembler contextAssembler, ReviewPublisher publisher,
            ExecutorService executor) {
        this.bitbucket = bitbucket;
        this.properties = properties;
        this.strategies = strategies;
        this.guidelinesLoader = guidelinesLoader;
        this.contextAssembler = contextAssembler;
        this.publisher = publisher;
        this.executor = executor;
    }

    public record Options(boolean force, boolean dryRun) {}

    public ReviewOutcome run(String workspace, String repo, long prId, Options options) {
        PullRequestInfo pr = bitbucket.getPullRequest(workspace, repo, prId);
        List<PrComment> comments = bitbucket.listComments(workspace, repo, prId);

        if (!options.force()) {
            Optional<String> reviewed = comments.stream()
                    .filter(c -> !c.deleted() && c.inlinePath() == null)
                    .map(c -> Markers.summaryCommit(c.raw()))
                    .flatMap(Optional::stream)
                    .reduce((a, b) -> b);
            if (reviewed.isPresent() && sameCommit(reviewed.get(), pr.sourceCommit())) {
                log.info("{} commit {} already reviewed; skipping", pr.key(), pr.sourceCommit());
                return ReviewOutcome.skipped(pr, "commit " + pr.sourceCommit() + " was already reviewed");
            }
        }

        List<FileDiff> files = DiffParser.parse(bitbucket.getDiff(workspace, repo, prId));
        RepoGuidelines guidelines = guidelinesLoader.load(pr);
        PathFilter filter = new PathFilter(properties.review().ignore()).with(guidelines.ignore());
        List<FileDiff> reviewable = new ArrayList<>();
        int ignored = 0;
        for (FileDiff f : files) {
            if (filter.isIgnored(f.path()) || f.binary()) {
                ignored++;
            } else if (f.status() != FileDiff.Status.DELETED && !f.hunks().isEmpty()) {
                reviewable.add(f);
            }
        }
        log.info("Reviewing {} ({} files in diff, {} reviewable, {} ignored)", pr.key(), files.size(), reviewable.size(), ignored);

        ReviewContext context = new ReviewContext(pr, files, guidelines);
        ReviewExecutor reviewer = strategies.reviewExecutor(guidelines);

        CompletableFuture<PrSummary> summaryFuture = properties.summary().enabled()
                ? CompletableFuture.supplyAsync(() -> summarize(pr, files, filter), executor)
                : CompletableFuture.completedFuture(null);

        List<FileBatcher.Batch> batches = FileBatcher.batch(reviewable, properties.review().maxDiffTokensPerBatch());
        String system = PromptBuilder.reviewSystem(guidelines);
        List<CompletableFuture<List<Finding>>> batchFutures = new ArrayList<>();
        for (int i = 0; i < batches.size(); i++) {
            FileBatcher.Batch batch = batches.get(i);
            int index = i + 1;
            batchFutures.add(CompletableFuture.supplyAsync(() -> {
                String extra = contextAssembler.assemble(context, batch.files());
                String user = PromptBuilder.reviewUser(pr, batch.renderedDiff(), extra, index, batches.size(), reviewable);
                return reviewer.review(system, user);
            }, executor));
        }

        List<Finding> raw = new ArrayList<>();
        int errors = 0;
        for (CompletableFuture<List<Finding>> f : batchFutures) {
            try {
                raw.addAll(f.join());
            } catch (CompletionException e) {
                errors++;
                log.error("Review batch failed for {}: {}", pr.key(), e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
            }
        }

        PrSummary summary = null;
        String summaryError = null;
        try {
            summary = summaryFuture.join();
        } catch (CompletionException e) {
            summaryError = e.getCause() == null ? e.getMessage() : e.getCause().getMessage();
            log.error("Summary failed for {}: {}", pr.key(), summaryError);
        }

        List<Finding> findings = selectFindings(raw, reviewable);
        int dropped = raw.size() - findings.size();
        ReviewOutcome outcome = new ReviewOutcome(pr, summary, summaryError, findings, List.of(), dropped, ignored,
                errors, properties.review().minSeverity(), reviewer.describe(), null);

        if (options.dryRun()) {
            return outcome;
        }
        if (errors > 0 && errors == batches.size() && summary == null) {
            throw new IllegalStateException("Review of " + pr.key() + " failed completely; nothing posted");
        }
        return publisher.publish(outcome, comments).outcome();
    }

    /** Line validation, deduplication, severity threshold, ordering and the comment cap. */
    List<Finding> selectFindings(List<Finding> raw, List<FileDiff> reviewable) {
        LineValidator validator = new LineValidator(reviewable, properties.review().lineSnapDistance());
        Severity min = properties.review().minSeverity();
        Map<String, Finding> unique = new LinkedHashMap<>();
        for (Finding f : raw) {
            Optional<Finding> valid = validator.validate(f);
            if (valid.isEmpty() || !valid.get().severity().atLeast(min)) {
                continue;
            }
            Finding v = valid.get();
            String key = v.path() + ":" + v.line() + ":" + v.fingerprint();
            unique.merge(key, v, (a, b) -> a.severity().ordinal() <= b.severity().ordinal() ? a : b);
        }
        return unique.values().stream()
                .sorted(Comparator.comparing(Finding::severity).thenComparing(Finding::path).thenComparingInt(Finding::line))
                .limit(Math.max(0, properties.review().maxComments()))
                .toList();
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
        return FindingParser.parseSummary(answer.json(), answer.provider());
    }

    static boolean sameCommit(String a, String b) {
        if (a == null || b == null || a.isBlank() || b.isBlank()) {
            return false;
        }
        return a.startsWith(b) || b.startsWith(a);
    }
}
