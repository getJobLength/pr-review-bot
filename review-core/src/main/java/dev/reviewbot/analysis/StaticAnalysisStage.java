package dev.reviewbot.analysis;

import dev.reviewbot.context.ReviewContext;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.review.Finding;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs the configured {@link StaticAnalyzer}s for a review and combines their results with the model's:
 *
 * <ol>
 *   <li>results are mapped to files of the diff (report paths may be absolute or relative to a source root) and kept
 *       only on lines the pull request added or changed;</li>
 *   <li>they are given to the model as context for the batch that contains the file;</li>
 *   <li>results the model did not already report (same file and category, within {@value #NEAR_LINES} lines)
 *       become findings,
 *       attributed to the tool, up to {@code maxFindings}.</li>
 * </ol>
 */
public class StaticAnalysisStage {

    static final int NEAR_LINES = 2;
    private static final Logger log = LoggerFactory.getLogger(StaticAnalysisStage.class);
    private static final int MAX_CONTEXT_RESULTS_PER_FILE = 30;

    private final List<StaticAnalyzer> analyzers;
    private final int maxFindings;

    public StaticAnalysisStage(List<StaticAnalyzer> analyzers, int maxFindings) {
        this.analyzers = List.copyOf(analyzers);
        this.maxFindings = maxFindings;
    }

    public boolean isEmpty() {
        return analyzers.isEmpty();
    }

    /** Collects the results that fall on changed lines of {@code reviewable}. */
    public Run run(ReviewContext context, List<FileDiff> reviewable, StaticAnalysisRules rules) {
        if (analyzers.isEmpty() || !rules.enabled() || reviewable.isEmpty()) {
            return Run.EMPTY;
        }
        List<AnalyzerFinding> onDiff = new ArrayList<>();
        for (StaticAnalyzer analyzer : analyzers) {
            List<AnalyzerFinding> results;
            try {
                results = analyzer.analyze(context);
            } catch (RuntimeException e) {
                log.warn("Static analyzer {} failed: {}", analyzer.name(), e.getMessage());
                continue;
            }
            for (AnalyzerFinding f : results) {
                Optional<String> path = matchPath(f.path(), reviewable);
                if (path.isEmpty() || f.line() <= 0 || rules.ignores(f)) {
                    continue;
                }
                boolean added = reviewable.stream().anyMatch(d -> d.path().equals(path.get())
                        && !d.binary() && d.addedLines().contains(f.line()));
                if (added) {
                    onDiff.add(f.withPath(path.get()));
                }
            }
        }
        onDiff.sort(Comparator.comparing(AnalyzerFinding::severity).thenComparing(AnalyzerFinding::path)
                .thenComparingInt(AnalyzerFinding::line));
        log.info("Static analysis: {} result(s) on changed lines", onDiff.size());
        return new Run(onDiff, rules, maxFindings);
    }

    /** A report path matches a diff path exactly, or one is a path-suffix of the other (source roots, workspaces). */
    static Optional<String> matchPath(String reportPath, List<FileDiff> files) {
        if (reportPath.isEmpty()) {
            return Optional.empty();
        }
        String p = reportPath.replace('\\', '/');
        for (FileDiff f : files) {
            if (f.path().equals(p)) {
                return Optional.of(f.path());
            }
        }
        for (FileDiff f : files) {
            if (f.path().endsWith("/" + p) || p.endsWith("/" + f.path())) {
                return Optional.of(f.path());
            }
        }
        return Optional.empty();
    }

    static Finding toFinding(AnalyzerFinding f) {
        String rule = f.rule().isEmpty() ? "" : " `" + f.rule() + "`";
        String title = f.message().length() > 120 ? f.message().substring(0, 117) + "..." : f.message();
        return new Finding(f.path(), f.line(), f.severity(), f.category(), title.isEmpty() ? f.tool() + rule : title,
                f.tool() + rule + ": " + f.message(), null, List.of(f.tool()));
    }

    /** The results of one review. */
    public static final class Run {

        public static final Run EMPTY = new Run(List.of(), StaticAnalysisRules.defaults(dev.reviewbot.review.Severity.NIT), 0);

        private final List<AnalyzerFinding> onDiff;
        private final StaticAnalysisRules rules;
        private final int maxFindings;

        Run(List<AnalyzerFinding> onDiff, StaticAnalysisRules rules, int maxFindings) {
            this.onDiff = List.copyOf(onDiff);
            this.rules = rules;
            this.maxFindings = maxFindings;
        }

        public List<AnalyzerFinding> results() {
            return onDiff;
        }

        /** Markdown for the review prompt: the results on these files, or empty. */
        public String contextFor(List<FileDiff> files) {
            if (onDiff.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder();
            for (FileDiff file : files) {
                List<AnalyzerFinding> mine = onDiff.stream().filter(f -> f.path().equals(file.path()))
                        .limit(MAX_CONTEXT_RESULTS_PER_FILE).toList();
                for (AnalyzerFinding f : mine) {
                    sb.append("- `").append(f.path()).append(':').append(f.line()).append("` ").append(f.tool())
                            .append(f.rule().isEmpty() ? "" : " " + f.rule()).append(" (").append(f.severity().label())
                            .append("): ").append(f.message()).append('\n');
                }
            }
            if (sb.isEmpty()) {
                return "";
            }
            return "## Static analysis results on the changed lines\n\n"
                    + "These come from tools (Checkstyle, PMD, SpotBugs, ...). They are reported separately; do not repeat "
                    + "them as findings, but use them, and report a real problem they point to only if you can add "
                    + "something the tool did not say.\n\n" + sb;
        }

        /** Findings to add (not already reported by the model, at or above the minimum severity) and the summary. */
        public Merged merge(List<Finding> modelFindings) {
            Map<String, Integer> perTool = new LinkedHashMap<>(onDiff.stream()
                    .collect(Collectors.groupingBy(AnalyzerFinding::tool, LinkedHashMap::new, Collectors.summingInt(f -> 1))));
            List<Finding> add = new ArrayList<>();
            int duplicates = 0;
            for (AnalyzerFinding f : onDiff) {
                boolean known = modelFindings.stream().anyMatch(m -> m.path().equals(f.path())
                        && Math.abs(m.line() - f.line()) <= NEAR_LINES && m.category() == f.category());
                if (known) {
                    duplicates++;
                } else if (f.severity().atLeast(rules.minSeverity()) && add.size() < maxFindings) {
                    add.add(toFinding(f));
                }
            }
            return new Merged(add, new StaticAnalysisReport(perTool, add.size(), duplicates));
        }
    }

    public record Merged(List<Finding> findings, StaticAnalysisReport report) {}
}
