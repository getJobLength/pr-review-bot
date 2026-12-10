package dev.reviewbot.context;

import dev.reviewbot.diff.PathFilter;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Repository-specific settings from {@code .reviewbot.yml} / {@code REVIEWBOT.md}: review instructions, extra ignore
 * globs, instructions for specific paths, rules for automatic reviews and the review profile.
 */
public record RepoGuidelines(String instructions, List<String> ignore, List<PathInstruction> pathInstructions,
        AutoReview autoReview, String profile) {

    public static final RepoGuidelines NONE = new RepoGuidelines("", List.of());

    public RepoGuidelines {
        instructions = instructions == null ? "" : instructions.strip();
        ignore = ignore == null ? List.of() : List.copyOf(ignore);
        pathInstructions = pathInstructions == null ? List.of() : List.copyOf(pathInstructions);
        autoReview = autoReview == null ? AutoReview.DEFAULT : autoReview;
        profile = profile == null || profile.isBlank() ? null : profile.strip().toLowerCase(Locale.ROOT);
    }

    public RepoGuidelines(String instructions, List<String> ignore) {
        this(instructions, ignore, List.of(), AutoReview.DEFAULT, null);
    }

    /** The same guidelines with other instructions. */
    public RepoGuidelines withInstructions(String newInstructions) {
        return new RepoGuidelines(newInstructions, ignore, pathInstructions, autoReview, profile);
    }

    public boolean isEmpty() {
        return instructions.isEmpty() && ignore.isEmpty() && pathInstructions.isEmpty();
    }

    /** Instructions that apply to the given paths, rendered as a Markdown list (empty when none apply). */
    public String instructionsFor(List<String> paths) {
        StringBuilder sb = new StringBuilder();
        for (PathInstruction pi : pathInstructions) {
            PathFilter filter = new PathFilter(List.of(pi.path()));
            List<String> matching = paths.stream().filter(filter::isIgnored).toList();
            if (!matching.isEmpty()) {
                sb.append("- For `").append(pi.path()).append("` (").append(String.join(", ", matching)).append("): ")
                        .append(pi.instructions().strip().replace("\n", "\n  ")).append('\n');
            }
        }
        return sb.toString();
    }

    /** Extra review instructions for files matching a glob. */
    public record PathInstruction(String path, String instructions) {}

    /**
     * When automatic reviews run. Manual commands ({@code @reviewbot review}) always run.
     *
     * @param baseBranches regular expressions for target branches; empty means all branches
     */
    public record AutoReview(boolean enabled, List<String> baseBranches, List<String> ignoreTitleKeywords) {

        public static final AutoReview DEFAULT = new AutoReview(true, List.of(), List.of());

        public AutoReview {
            baseBranches = baseBranches == null ? List.of() : List.copyOf(baseBranches);
            ignoreTitleKeywords = ignoreTitleKeywords == null ? List.of() : List.copyOf(ignoreTitleKeywords);
        }

        /** Why an automatic review should be skipped, or null when it should run. */
        public String skipReason(String title, String baseBranch) {
            if (!enabled) {
                return "automatic reviews are disabled in the repository configuration";
            }
            String lowerTitle = title == null ? "" : title.toLowerCase(Locale.ROOT);
            for (String keyword : ignoreTitleKeywords) {
                if (!keyword.isBlank() && lowerTitle.contains(keyword.toLowerCase(Locale.ROOT))) {
                    return "title contains \"" + keyword + "\"";
                }
            }
            if (!baseBranches.isEmpty() && baseBranch != null && !baseBranch.isBlank()) {
                boolean matches = baseBranches.stream().anyMatch(b -> matches(b, baseBranch));
                if (!matches) {
                    return "target branch " + baseBranch + " is not in auto_review.base_branches";
                }
            }
            return null;
        }

        private static boolean matches(String pattern, String branch) {
            try {
                return Pattern.compile(pattern).matcher(branch).matches();
            } catch (PatternSyntaxException e) {
                return pattern.equals(branch);
            }
        }
    }
}
