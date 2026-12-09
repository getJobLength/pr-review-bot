package dev.reviewbot.review;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Merges findings from several models. Two findings are duplicates when they are on the same file, within
 * {@code lineTolerance} lines, and their text is similar. The merged finding keeps the highest severity, the most
 * detailed explanation, and the union of the models that reported it.
 */
public class FindingMerger {

    private static final Set<String> STOP_WORDS = Set.of("the", "a", "an", "is", "are", "be", "to", "of", "in", "on",
            "and", "or", "this", "that", "it", "for", "with", "may", "can", "could", "should", "not", "if", "when");

    private final int lineTolerance;
    private final double titleThreshold;
    private final double textThreshold;

    public FindingMerger() {
        this(3, 0.5, 0.3);
    }

    public FindingMerger(int lineTolerance, double titleThreshold, double textThreshold) {
        this.lineTolerance = lineTolerance;
        this.titleThreshold = titleThreshold;
        this.textThreshold = textThreshold;
    }

    public List<Finding> merge(List<List<Finding>> perModel) {
        List<List<Finding>> clusters = new ArrayList<>();
        for (List<Finding> findings : perModel) {
            for (Finding f : findings) {
                List<Finding> target = null;
                for (List<Finding> cluster : clusters) {
                    if (cluster.stream().anyMatch(c -> isDuplicate(c, f))) {
                        target = cluster;
                        break;
                    }
                }
                if (target == null) {
                    target = new ArrayList<>();
                    clusters.add(target);
                }
                target.add(f);
            }
        }
        return clusters.stream().map(FindingMerger::combine).toList();
    }

    public boolean isDuplicate(Finding a, Finding b) {
        if (!a.path().equals(b.path()) || Math.abs(a.line() - b.line()) > lineTolerance) {
            return false;
        }
        if (jaccard(tokens(a.title()), tokens(b.title())) >= titleThreshold) {
            return true;
        }
        double text = jaccard(tokens(a.title() + " " + a.body()), tokens(b.title() + " " + b.body()));
        return text >= textThreshold
                || (a.line() == b.line() && a.category() == b.category() && text >= textThreshold / 2);
    }

    private static Finding combine(List<Finding> cluster) {
        Finding best = cluster.getFirst();
        for (Finding f : cluster) {
            if (f.severity().ordinal() < best.severity().ordinal()
                    || (f.severity() == best.severity() && f.body().length() > best.body().length())) {
                best = f;
            }
        }
        Set<String> models = new LinkedHashSet<>();
        String suggestion = best.suggestion();
        for (Finding f : cluster) {
            models.addAll(f.models());
            if (suggestion == null) {
                suggestion = f.suggestion();
            }
        }
        return new Finding(best.path(), best.line(), best.severity(), best.category(), best.title(), best.body(),
                suggestion, List.copyOf(models));
    }

    static Set<String> tokens(String text) {
        return Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^a-z0-9_]+"))
                .filter(t -> t.length() > 1 && !STOP_WORDS.contains(t))
                .collect(Collectors.toCollection(HashSet::new));
    }

    static double jaccard(Set<String> a, Set<String> b) {
        if (a.isEmpty() && b.isEmpty()) {
            return 0;
        }
        Set<String> inter = new HashSet<>(a);
        inter.retainAll(b);
        Set<String> union = new HashSet<>(a);
        union.addAll(b);
        return (double) inter.size() / union.size();
    }
}
