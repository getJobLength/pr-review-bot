package dev.reviewbot.review;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Markdown for the summary comment and the inline finding comments. */
public class CommentFormatter {

    private final Markers markers;
    private final String triggerPhrase;

    public CommentFormatter(Markers markers, String triggerPhrase) {
        this.markers = markers;
        this.triggerPhrase = triggerPhrase;
    }

    public String inline(Finding f) {
        StringBuilder sb = new StringBuilder();
        sb.append(f.severity().emoji()).append(" **").append(capitalize(f.severity().label())).append(" · ")
                .append(f.category().label()).append("** — ").append(f.title()).append("\n\n");
        sb.append(f.body()).append('\n');
        if (f.suggestion() != null) {
            sb.append("\nSuggested change:\n\n```suggestion\n").append(f.suggestion().stripTrailing()).append("\n```\n");
        }
        if (!f.models().isEmpty()) {
            sb.append("\n_Reported by: ").append(String.join(", ", f.models())).append("_");
        }
        sb.append(markers.finding(f.fingerprint()));
        return sb.toString();
    }

    public String summary(ReviewOutcome outcome) {
        StringBuilder sb = new StringBuilder("## \uD83E\uDD16 AI review\n\n");
        PrSummary s = outcome.summary();
        if (s != null) {
            if (!s.overview().isBlank()) {
                sb.append(s.overview()).append("\n\n");
            }
            sb.append("**Risk:** ").append(riskBadge(s.risk()));
            if (!s.riskRationale().isBlank()) {
                sb.append(" — ").append(s.riskRationale());
            }
            sb.append("\n\n");
            if (!s.walkthrough().isEmpty()) {
                sb.append("### Walkthrough\n\n| File | Change |\n|---|---|\n");
                for (PrSummary.FileChange c : s.walkthrough()) {
                    sb.append("| `").append(cell(c.path())).append("` | ").append(cell(c.summary())).append(" |\n");
                }
                sb.append('\n');
            }
        } else if (outcome.summaryError() != null) {
            sb.append("_Summary unavailable: ").append(outcome.summaryError()).append("_\n\n");
        }

        List<Finding> findings = outcome.findings();
        sb.append("### Findings\n\n");
        if (outcome.reviewErrors() > 0 && findings.isEmpty()) {
            sb.append("_The review could not be completed (").append(outcome.reviewErrors())
                    .append(" batch(es) failed). See the bot logs._\n\n");
        } else if (findings.isEmpty()) {
            sb.append("No issues found at or above **").append(outcome.minSeverity().label()).append("** severity. \u2705\n\n");
        } else {
            Map<Severity, Integer> counts = new EnumMap<>(Severity.class);
            findings.forEach(f -> counts.merge(f.severity(), 1, Integer::sum));
            counts.forEach((sev, n) -> sb.append("- ").append(sev.emoji()).append(' ')
                    .append(capitalize(sev.label())).append(": ").append(n).append('\n'));
            sb.append('\n');
            List<Finding> notInline = outcome.notPostedInline();
            if (!notInline.isEmpty()) {
                sb.append("**Not posted inline (").append(notInline.size()).append("):**\n\n");
                for (Finding f : notInline) {
                    sb.append("- ").append(f.severity().emoji()).append(" `").append(f.path()).append(':').append(f.line())
                            .append("` **").append(f.title()).append("** — ").append(oneLine(f.body())).append('\n');
                }
                sb.append('\n');
            }
            if (outcome.reviewErrors() > 0) {
                sb.append("_Note: ").append(outcome.reviewErrors()).append(" batch(es) failed; results may be incomplete._\n\n");
            }
        }
        if (outcome.droppedFindings() > 0 || outcome.ignoredFiles() > 0) {
            sb.append("_");
            if (outcome.ignoredFiles() > 0) {
                sb.append(outcome.ignoredFiles()).append(" file(s) skipped by ignore rules. ");
            }
            if (outcome.droppedFindings() > 0) {
                sb.append(outcome.droppedFindings())
                        .append(" finding(s) dropped (outside the diff, below the severity threshold, or over the comment limit).");
            }
            sb.append("_\n\n");
        }
        sb.append("---\n_Reviewed commit `").append(shortHash(outcome.pr().sourceCommit())).append("` with ")
                .append(outcome.reviewModels());
        if (s != null && s.model() != null) {
            sb.append("; summary by ").append(s.model());
        }
        sb.append(". Comment `").append(triggerPhrase).append("` to re-run._");
        sb.append(markers.summary(outcome.pr().sourceCommit()));
        return sb.toString();
    }

    private static String riskBadge(String risk) {
        return switch (risk) {
            case "low" -> "\uD83D\uDFE2 low";
            case "medium" -> "\uD83D\uDFE1 medium";
            case "high" -> "\uD83D\uDD34 high";
            default -> risk;
        };
    }

    private static String cell(String s) {
        return s == null ? "" : s.replace("|", "\\|").replace("\r", "").replace("\n", " ");
    }

    private static String oneLine(String s) {
        String t = s.replace("\r", "").replace("\n", " ").strip();
        return t.length() > 300 ? t.substring(0, 300) + "..." : t;
    }

    private static String shortHash(String h) {
        return h == null ? "" : h.length() > 12 ? h.substring(0, 12) : h;
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : s.substring(0, 1).toUpperCase(Locale.ROOT) + s.substring(1);
    }
}
