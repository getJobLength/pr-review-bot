package dev.reviewbot.review;

import dev.reviewbot.context.TokenBudget;
import dev.reviewbot.diff.DiffRenderer;
import dev.reviewbot.diff.FileDiff;
import java.util.ArrayList;
import java.util.List;

/** Greedily packs rendered file diffs into batches that fit a token budget; oversized files are truncated. */
public final class FileBatcher {

    private FileBatcher() {}

    public record Batch(List<FileDiff> files, String renderedDiff) {}

    public static List<Batch> batch(List<FileDiff> files, int maxTokens) {
        int maxChars = Math.max(1000, maxTokens * TokenBudget.CHARS_PER_TOKEN);
        List<Batch> batches = new ArrayList<>();
        List<FileDiff> current = new ArrayList<>();
        StringBuilder rendered = new StringBuilder();
        for (FileDiff file : files) {
            String r = DiffRenderer.render(file, maxChars) + "\n";
            if (!current.isEmpty() && rendered.length() + r.length() > maxChars) {
                batches.add(new Batch(List.copyOf(current), rendered.toString()));
                current.clear();
                rendered.setLength(0);
            }
            current.add(file);
            rendered.append(r);
        }
        if (!current.isEmpty()) {
            batches.add(new Batch(List.copyOf(current), rendered.toString()));
        }
        return batches;
    }
}
