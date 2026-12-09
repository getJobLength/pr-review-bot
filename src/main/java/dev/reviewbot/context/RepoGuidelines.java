package dev.reviewbot.context;

import java.util.List;

/** Repository-specific review instructions and extra ignore globs from {@code .reviewbot.yml} / {@code REVIEWBOT.md}. */
public record RepoGuidelines(String instructions, List<String> ignore) {

    public static final RepoGuidelines NONE = new RepoGuidelines("", List.of());

    public RepoGuidelines {
        instructions = instructions == null ? "" : instructions.strip();
        ignore = ignore == null ? List.of() : List.copyOf(ignore);
    }

    public boolean isEmpty() {
        return instructions.isEmpty() && ignore.isEmpty();
    }
}
