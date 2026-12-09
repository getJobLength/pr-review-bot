package dev.reviewbot.review;

import dev.reviewbot.context.RepoGuidelines;
import dev.reviewbot.llm.LlmProvider;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * {@code ensemble} strategy: every provider reviews in parallel, findings are merged and deduplicated, and an optional
 * judge provider consolidates them. Providers that fail are skipped; the review fails only if all of them fail.
 */
public class EnsembleReviewExecutor implements ReviewExecutor {

    private static final Logger log = LoggerFactory.getLogger(EnsembleReviewExecutor.class);

    private final List<LlmProvider> providers;
    private final LlmProvider judge;
    private final FindingMerger merger;
    private final ExecutorService executor;
    private final RepoGuidelines guidelines;

    public EnsembleReviewExecutor(List<LlmProvider> providers, LlmProvider judge, FindingMerger merger,
            ExecutorService executor, RepoGuidelines guidelines) {
        if (providers.isEmpty()) {
            throw new IllegalArgumentException("ensemble needs at least one provider");
        }
        this.providers = List.copyOf(providers);
        this.judge = judge;
        this.merger = merger;
        this.executor = executor;
        this.guidelines = guidelines;
    }

    @Override
    public List<Finding> review(String system, String user) {
        List<CompletableFuture<List<Finding>>> futures = providers.stream()
                .map(p -> CompletableFuture.supplyAsync(dev.reviewbot.llm.UsageLedger.propagate(
                        () -> new ProviderReviewExecutor(p).review(system, user)), executor))
                .toList();
        List<List<Finding>> results = new ArrayList<>();
        RuntimeException lastError = null;
        for (int i = 0; i < futures.size(); i++) {
            try {
                results.add(futures.get(i).join());
            } catch (CompletionException e) {
                RuntimeException cause = e.getCause() instanceof RuntimeException r ? r : e;
                log.warn("Ensemble member {} failed: {}", providers.get(i).name(), cause.getMessage());
                lastError = cause;
            }
        }
        if (results.isEmpty()) {
            throw lastError != null ? lastError : new IllegalStateException("no ensemble results");
        }
        List<Finding> merged = merger.merge(results);
        if (judge == null || merged.isEmpty()) {
            return merged;
        }
        try {
            LlmProvider.Attributed answer = judge.completeAttributed(PromptBuilder.judgeSystem(guidelines),
                    PromptBuilder.judgeUser(user, merged), ReviewSchemas.FINDINGS);
            return FindingParser.parse(answer.json(), null).stream()
                    .map(f -> inheritModels(f, merged, answer.provider()))
                    .toList();
        } catch (RuntimeException e) {
            log.warn("Judge {} failed, using merged findings: {}", judge.name(), e.getMessage());
            return merged;
        }
    }

    /** Judged findings keep the attribution of the candidate they came from. */
    private Finding inheritModels(Finding judged, List<Finding> merged, String judgeName) {
        return merged.stream()
                .filter(m -> merger.isDuplicate(m, judged))
                .findFirst()
                .map(m -> judged.withModels(m.models()))
                .orElse(judged.withModels(List.of(judgeName)));
    }

    @Override
    public String describe() {
        String names = providers.stream().map(LlmProvider::name).collect(Collectors.joining(", "));
        return "ensemble(" + names + ")" + (judge == null ? "" : " + judge " + judge.name());
    }
}
