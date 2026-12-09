package dev.reviewbot.analysis;

import java.util.Map;
import java.util.TreeMap;

/**
 * What static analysis contributed to one review, for the summary.
 *
 * @param onChangedLines results per tool on lines the pull request changed
 * @param posted         of those, how many were posted as findings
 * @param duplicates     of those, how many the model had already reported (not posted twice)
 */
public record StaticAnalysisReport(Map<String, Integer> onChangedLines, int posted, int duplicates) {

    public static final StaticAnalysisReport NONE = new StaticAnalysisReport(Map.of(), 0, 0);

    public StaticAnalysisReport {
        onChangedLines = onChangedLines == null ? Map.of() : Map.copyOf(new TreeMap<>(onChangedLines));
    }

    public boolean isEmpty() {
        return onChangedLines.isEmpty();
    }

    public int total() {
        return onChangedLines.values().stream().mapToInt(Integer::intValue).sum();
    }

    /** For example "Checkstyle 3, PMD 1: 2 posted, 1 already reported by the model, 1 below the severity threshold". */
    public String describe() {
        if (isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        new TreeMap<>(onChangedLines).forEach((tool, n) -> sb.append(sb.isEmpty() ? "" : ", ").append(tool).append(' ').append(n));
        sb.append(" result(s) on changed lines: ").append(posted).append(" posted");
        if (duplicates > 0) {
            sb.append(", ").append(duplicates).append(" already reported by the model");
        }
        int other = total() - posted - duplicates;
        if (other > 0) {
            sb.append(", ").append(other).append(" filtered (severity or limit)");
        }
        return sb.toString();
    }
}
