package dev.reviewbot.review;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Markdown for everything the bot writes: the summary comment (walkthrough, changes, diagram, review status, nitpicks,
 * commands), inline finding comments, the PR description section and short replies.
 *
 * <p>{@code rich} output uses collapsible {@code <details>} blocks and Mermaid, which GitHub renders; plain output is
 * used for hosts that do not (Bitbucket).
 */
public class CommentFormatter {

    private static final String TITLE = "## \uD83E\uDD16 AI review";
    private static final String PAUSED_BANNER = "> \u23F8\uFE0F **Automatic reviews are paused.**";
    private static final Pattern DESCRIPTION_SECTION = Pattern.compile(
            "(?s)(?:<!-- " + Markers.DESCRIPTION_START + " -->|\\[//]: # \\(" + Markers.DESCRIPTION_START + "\\))"
                    + ".*?(?:<!-- " + Markers.DESCRIPTION_END + " -->|\\[//]: # \\(" + Markers.DESCRIPTION_END + "\\))");

    private final Markers markers;
    private final String mention;
    private final String triggerPhrase;

    public CommentFormatter(Markers markers, String mention, String triggerPhrase) {
        this.markers = markers;
        this.mention = mention == null || mention.isBlank() ? "@reviewbot" : mention.strip();
        this.triggerPhrase = triggerPhrase == null || triggerPhrase.isBlank() ? this.mention + " review" : triggerPhrase;
    }

    public CommentFormatter(Markers markers, String triggerPhrase) {
        this(markers, triggerPhrase == null ? null : triggerPhrase.strip().split("\\s+")[0], triggerPhrase);
    }

    public Markers markers() {
        return markers;
    }

    public String mention() {
        return mention;
    }

    // ---------------------------------------------------------------- inline comments

    public String inline(Finding f) {
        return inline(f, false);
    }

    public String inline(Finding f, boolean rich) {
        StringBuilder sb = new StringBuilder();
        sb.append(f.severity().emoji()).append(" **").append(capitalize(f.severity().label())).append(" · ")
                .append(f.category().label()).append("** — ").append(f.title()).append("\n\n");
        sb.append(f.body()).append('\n');
        if (f.suggestion() != null) {
            sb.append("\nSuggested change:\n\n```suggestion\n").append(f.suggestion().stripTrailing()).append("\n```\n");
        }
        if (rich) {
            sb.append('\n').append(collapsible(true, "\uD83E\uDD16 Prompt for AI agents",
                    "```\n" + agentPrompt(f) + "\n```"));
        }
        if (!f.models().isEmpty()) {
            sb.append("\n_Reported by: ").append(String.join(", ", f.models())).append("_");
        }
        sb.append(markers.finding(f.fingerprint()));
        return sb.toString();
    }

    /** A self-contained instruction a coding agent can act on without seeing the review. */
    static String agentPrompt(Finding f) {
        String body = oneLine(f.body());
        return "In " + f.path() + " around line " + f.line() + ": " + f.title() + ". " + body
                + (f.suggestion() != null ? " Apply the suggested replacement or an equivalent fix." : "")
                + " Verify the fix against the surrounding code and keep the change minimal.";
    }

    // ---------------------------------------------------------------- summary comment

    public String summary(ReviewOutcome outcome) {
        return summary(outcome, false, false);
    }

    public String summary(ReviewOutcome outcome, boolean rich, boolean paused) {
        StringBuilder sb = new StringBuilder(TITLE).append("\n\n");
        if (paused) {
            sb.append(pausedBanner()).append("\n\n");
        }
        PrSummary s = outcome.summary();
        if (s != null) {
            appendWalkthrough(sb, s, rich);
        } else if (outcome.summaryError() != null) {
            sb.append("_Summary unavailable: ").append(outcome.summaryError()).append("_\n\n");
        }
        appendFindings(sb, outcome, rich);
        appendDetails(sb, outcome, s, rich);
        sb.append(collapsible(rich, "\uD83E\uDEA7 Commands", commandsTable()));
        boolean incomplete = outcome.reviewErrors() > 0;
        sb.append(incomplete ? "---\n_Review of commit `" : "---\n_Reviewed commit `")
                .append(shortHash(outcome.pr().sourceCommit())).append(incomplete ? "` was incomplete; models: " : "` with ")
                .append(outcome.reviewModels());
        if (s != null && s.model() != null) {
            sb.append("; summary by ").append(s.model());
        }
        sb.append(". Comment `").append(triggerPhrase).append("` to re-run._");
        // An incomplete review does not count as reviewed: the next run reviews everything again.
        sb.append(markers.summary(incomplete ? null : outcome.pr().sourceCommit()));
        if (paused) {
            sb.append(markers.paused());
        }
        return sb.toString();
    }

    private void appendWalkthrough(StringBuilder sb, PrSummary s, boolean rich) {
        sb.append("### Walkthrough\n\n");
        if (!s.overview().isBlank()) {
            sb.append(s.overview()).append("\n\n");
        }
        sb.append("**Risk:** ").append(riskBadge(s.risk()));
        if (!s.riskRationale().isBlank()) {
            sb.append(" — ").append(s.riskRationale());
        }
        sb.append("\n\n");
        if (s.effort() > 0) {
            sb.append("**Estimated review effort:** \uD83C\uDFAF ").append(s.effort()).append(" (")
                    .append(effortLabel(s.effort())).append(')');
            if (s.effortMinutes() > 0) {
                sb.append(" | \u23F1\uFE0F ~").append(s.effortMinutes()).append(" minutes");
            }
            sb.append("\n\n");
        }
        if (!s.walkthrough().isEmpty()) {
            sb.append("### Changes\n\n| File(s) | Change |\n|---|---|\n");
            for (PrSummary.FileChange c : s.walkthrough()) {
                sb.append("| ");
                for (int i = 0; i < c.paths().size(); i++) {
                    sb.append(i == 0 ? "" : lineBreak(rich))
                            .append('`').append(cell(c.paths().get(i))).append('`');
                }
                sb.append(" | ").append(cell(c.summary())).append(" |\n");
            }
            sb.append('\n');
        }
        if (rich && !s.sequenceDiagram().isBlank()) {
            sb.append(collapsible(true, "Sequence diagram", "```mermaid\n" + s.sequenceDiagram() + "\n```"));
        }
    }

    private void appendFindings(StringBuilder sb, ReviewOutcome outcome, boolean rich) {
        List<Finding> findings = outcome.findings();
        sb.append("### Review\n\n");
        if (outcome.autoResolved() > 0) {
            sb.append("✅ **").append(outcome.autoResolved())
                    .append(" earlier comment(s) addressed by the new commits.**\n\n");
        }
        if (outcome.reviewErrors() > 0 && findings.isEmpty() && outcome.nitpicks().isEmpty()) {
            sb.append("_The review could not be completed (").append(outcome.reviewErrors())
                    .append(" batch(es) failed). See the bot logs._\n\n");
            return;
        }
        int inline = findings.size() - outcome.notPostedInline().size();
        sb.append("**Actionable comments posted: ").append(Math.max(0, inline)).append("**\n\n");
        if (findings.isEmpty() && outcome.nitpicks().isEmpty()) {
            sb.append("No issues found at or above **").append(outcome.minSeverity().label()).append("** severity. \u2705\n\n");
        } else if (!findings.isEmpty()) {
            Map<Severity, Integer> counts = new EnumMap<>(Severity.class);
            findings.forEach(f -> counts.merge(f.severity(), 1, Integer::sum));
            counts.forEach((sev, n) -> sb.append("- ").append(sev.emoji()).append(' ')
                    .append(capitalize(sev.label())).append(": ").append(n).append('\n'));
            sb.append('\n');
        }
        List<Finding> notInline = outcome.notPostedInline();
        if (!notInline.isEmpty()) {
            sb.append("**Not posted inline (").append(notInline.size()).append("):**\n\n");
            for (Finding f : notInline) {
                sb.append("- ").append(f.severity().emoji()).append(" `").append(f.path()).append(':').append(f.line())
                        .append("` **").append(f.title()).append("** — ").append(oneLine(f.body())).append('\n');
            }
            sb.append('\n');
        }
        if (!outcome.outsideDiff().isEmpty()) {
            sb.append(collapsible(rich, "\u26A0\uFE0F Outside diff range comments (" + outcome.outsideDiff().size() + ")",
                    groupedByFile(outcome.outsideDiff(), rich)));
        }
        if (!outcome.nitpicks().isEmpty()) {
            sb.append(collapsible(rich, "\uD83E\uDDF9 Nitpick comments (" + outcome.nitpicks().size() + ")",
                    groupedByFile(outcome.nitpicks(), rich)));
        }
        if (outcome.reviewErrors() > 0) {
            sb.append("_Note: ").append(outcome.reviewErrors()).append(" batch(es) failed; results may be incomplete._\n\n");
        }
    }

    private String groupedByFile(List<Finding> list, boolean rich) {
        Map<String, List<Finding>> byFile = new LinkedHashMap<>();
        list.forEach(f -> byFile.computeIfAbsent(f.path(), k -> new java.util.ArrayList<>()).add(f));
        StringBuilder sb = new StringBuilder();
        byFile.forEach((path, fs) -> {
            StringBuilder inner = new StringBuilder();
            for (Finding f : fs) {
                inner.append("- `").append(f.line()).append("` ").append(f.severity().emoji()).append(" **")
                        .append(f.title()).append("** — ").append(oneLine(f.body())).append('\n');
                if (f.suggestion() != null) {
                    inner.append("\n  ```\n  ").append(f.suggestion().stripTrailing().replace("\n", "\n  ")).append("\n  ```\n");
                }
            }
            sb.append(collapsible(rich, "`" + path + "` (" + fs.size() + ")", inner.toString().stripTrailing()));
        });
        return sb.toString().stripTrailing();
    }

    private void appendDetails(StringBuilder sb, ReviewOutcome outcome, PrSummary s, boolean rich) {
        StringBuilder d = new StringBuilder();
        if (!outcome.scope().isBlank()) {
            d.append("- **Reviewed:** ").append(outcome.scope()).append('\n');
        }
        if (outcome.filesReviewed() > 0) {
            d.append("- **Files reviewed:** ").append(outcome.filesReviewed()).append('\n');
        }
        if (outcome.ignoredFiles() > 0) {
            d.append("- ").append(outcome.ignoredFiles()).append(" file(s) skipped by ignore rules\n");
        }
        if (outcome.droppedFindings() > 0) {
            d.append("- ").append(outcome.droppedFindings())
                    .append(" finding(s) dropped (outside the diff, below the severity threshold, or over the comment limit)\n");
        }
        d.append("- **Models:** ").append(outcome.reviewModels());
        if (s != null && s.model() != null) {
            d.append("; summary by ").append(s.model());
        }
        d.append('\n');
        if (!outcome.cost().route().isEmpty()) {
            d.append("- **Model routing:** ").append(outcome.cost().route()).append('\n');
        }
        String analysis = outcome.analysis().describe();
        if (!analysis.isEmpty()) {
            d.append("- **Static analysis:** ").append(analysis).append('\n');
        }
        String cost = outcome.cost().describe();
        if (!cost.isEmpty()) {
            d.append("- **Cost:** ").append(cost).append('\n');
        }
        sb.append(collapsible(rich, "\uD83D\uDCDC Review details", d.toString().stripTrailing()));
    }

    // ---------------------------------------------------------------- commands, replies, description

    public String commandsTable() {
        return "| Command | What it does |\n|---|---|\n"
                + "| `" + mention + " review` | Review the changes since the last review (or everything on the first run) |\n"
                + "| `" + mention + " full review` | Review all changes from scratch |\n"
                + "| `" + mention + " pause` / `" + mention + " resume` | Stop or restart automatic reviews on this PR |\n"
                + "| `" + mention + " summary` | Regenerate the summary in the PR description |\n"
                + "| `" + mention + " resolve` | Resolve all review comments from the bot |\n"
                + "| `" + mention + " learn: <rule>` | Remember a team preference for future reviews of this repository |\n"
                + "| `" + mention + " learnings` / `" + mention + " forget <id>` | List or remove what I learned |\n"
                + "| `" + mention + " help` | Show this list |\n"
                + "| `" + mention + " <question>` | Ask about the PR; replies in a bot thread are answered too |\n"
                + "| `" + mention + " ignore` in the PR description | Skip automatic reviews for this PR |";
    }

    public String help() {
        return "Here is what I can do on this pull request:\n\n" + commandsTable() + markers.reply();
    }

    public String reply(String text) {
        return text.strip() + markers.reply();
    }

    public String pausedBanner() {
        return PAUSED_BANNER + " Comment `" + mention + " resume` to resume them.";
    }

    /** Adds or removes the paused banner and marker in an existing summary comment. */
    public String withPaused(String summaryBody, boolean paused) {
        String body = summaryBody.replace(pausedBanner() + "\n\n", "").replace(markers.paused(), "");
        body = body.replaceAll("\n*(<!-- reviewbot:paused -->|\\[//]: # \\(reviewbot:paused\\))", "");
        if (!paused) {
            return body;
        }
        int afterTitle = body.startsWith(TITLE) ? TITLE.length() + 2 : 0;
        String withBanner = afterTitle > 0 && afterTitle <= body.length()
                ? body.substring(0, afterTitle) + pausedBanner() + "\n\n" + body.substring(afterTitle)
                : pausedBanner() + "\n\n" + body;
        return withBanner + markers.paused();
    }

    /** A placeholder summary comment (used to hold state such as "paused" before the first review). */
    public String placeholder(boolean paused) {
        String body = TITLE + "\n\n" + (paused ? pausedBanner() + "\n\n" : "") + "_No review yet._" + markers.summary(null);
        return paused ? body + markers.paused() : body;
    }

    /** The high-level summary written into the PR description, between hidden markers. */
    public String descriptionSection(PrSummary s) {
        Map<String, List<String>> byKind = new LinkedHashMap<>();
        for (PrSummary.Highlight h : s.highlights()) {
            byKind.computeIfAbsent(h.label(), k -> new java.util.ArrayList<>()).add(h.text());
        }
        StringBuilder sb = new StringBuilder(markers.raw(Markers.DESCRIPTION_START)).append("\n## Summary by AI review\n\n");
        byKind.forEach((label, texts) -> {
            sb.append("- **").append(label).append("**\n");
            texts.forEach(t -> sb.append("  - ").append(oneLine(t)).append('\n'));
        });
        return sb.append(markers.raw(Markers.DESCRIPTION_END)).toString();
    }

    /** Puts the section into the description: replaces an earlier section or a "@reviewbot summary" placeholder, or appends. */
    public String applyDescription(String description, String section) {
        String current = description == null ? "" : description;
        Matcher m = DESCRIPTION_SECTION.matcher(current);
        if (m.find()) {
            return current.substring(0, m.start()) + section + current.substring(m.end());
        }
        Matcher placeholder = Pattern.compile(Pattern.quote(mention) + "\\s+summary", Pattern.CASE_INSENSITIVE).matcher(current);
        if (placeholder.find()) {
            return current.substring(0, placeholder.start()) + section + current.substring(placeholder.end());
        }
        return current.isBlank() ? section : current.stripTrailing() + "\n\n" + section;
    }

    /** The description without the bot's own section (so it is not fed back into prompts). */
    public static String withoutDescriptionSection(String description) {
        return description == null ? "" : DESCRIPTION_SECTION.matcher(description).replaceAll("").strip();
    }

    // ---------------------------------------------------------------- helpers

    static String collapsible(boolean rich, String title, String body) {
        if (rich) {
            return "<details>\n<summary>" + title + "</summary>\n\n" + body + "\n\n</details>\n\n";
        }
        return "**" + title + "**\n\n" + body + "\n\n";
    }

    private static String lineBreak(boolean rich) {
        return rich ? "<br>" : ", ";
    }

    private static String effortLabel(int effort) {
        return switch (effort) {
            case 1 -> "Trivial";
            case 2 -> "Simple";
            case 3 -> "Moderate";
            case 4 -> "Complex";
            default -> "Very complex";
        };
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

    static String oneLine(String s) {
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
