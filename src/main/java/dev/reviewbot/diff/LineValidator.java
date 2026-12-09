package dev.reviewbot.diff;

import dev.reviewbot.review.Finding;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Optional;

/**
 * Makes sure model findings point at lines that exist on the new side of the diff, because Bitbucket rejects or
 * misplaces inline comments elsewhere. Findings on other lines are snapped to the nearest added line (or nearest
 * line shown in the diff) within a maximum distance, otherwise dropped.
 */
public final class LineValidator {

    private final Map<String, FileDiff> files = new HashMap<>();
    private final int maxSnapDistance;

    public LineValidator(List<FileDiff> diff, int maxSnapDistance) {
        for (FileDiff f : diff) {
            if (f.status() != FileDiff.Status.DELETED && !f.binary()) {
                files.put(f.newPath(), f);
            }
        }
        this.maxSnapDistance = maxSnapDistance;
    }

    public Optional<Finding> validate(Finding finding) {
        FileDiff file = files.get(finding.path());
        if (file == null) {
            file = files.get(normalize(finding.path()));
        }
        if (file == null) {
            return Optional.empty();
        }
        Finding normalized = finding.path().equals(file.newPath()) ? finding
                : new Finding(file.newPath(), finding.line(), finding.severity(), finding.category(), finding.title(),
                        finding.body(), finding.suggestion(), finding.models());
        NavigableSet<Integer> commentable = file.commentableLines();
        if (commentable.contains(finding.line())) {
            return Optional.of(normalized);
        }
        Integer snapped = nearest(file.addedLines(), finding.line());
        if (snapped == null) {
            snapped = nearest(commentable, finding.line());
        }
        if (snapped == null || Math.abs(snapped - finding.line()) > maxSnapDistance) {
            return Optional.empty();
        }
        return Optional.of(normalized.withLine(snapped));
    }

    private static Integer nearest(NavigableSet<Integer> lines, int target) {
        Integer floor = lines.floor(target);
        Integer ceil = lines.ceiling(target);
        if (floor == null) {
            return ceil;
        }
        if (ceil == null) {
            return floor;
        }
        return target - floor <= ceil - target ? floor : ceil;
    }

    static String normalize(String path) {
        String p = path.strip();
        if (p.startsWith("./")) {
            p = p.substring(2);
        }
        if (p.startsWith("a/") || p.startsWith("b/")) {
            // git-style prefix; an exact match on the raw path is tried first, so real "a/" directories still work.
            p = p.substring(2);
        }
        if (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p;
    }
}
