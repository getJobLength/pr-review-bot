package dev.reviewbot.diff;

import java.util.List;
import java.util.NavigableSet;
import java.util.TreeSet;

/** All changes to one file in a unified diff. */
public record FileDiff(String oldPath, String newPath, Status status, boolean binary, List<Hunk> hunks) {

    public enum Status { ADDED, DELETED, MODIFIED, RENAMED }

    public FileDiff {
        hunks = List.copyOf(hunks);
    }

    /** The path a reviewer would refer to: the new path, or the old path for deleted files. */
    public String path() {
        return status == Status.DELETED ? oldPath : newPath;
    }

    /** New-side line numbers of added lines. */
    public NavigableSet<Integer> addedLines() {
        TreeSet<Integer> result = new TreeSet<>();
        for (Hunk hunk : hunks) {
            for (DiffLine line : hunk.lines()) {
                if (line.type() == DiffLine.Type.ADDED) {
                    result.add(line.newLine());
                }
            }
        }
        return result;
    }

    /** New-side line numbers that appear in the diff (added or context) and can carry an inline comment. */
    public NavigableSet<Integer> commentableLines() {
        TreeSet<Integer> result = new TreeSet<>();
        for (Hunk hunk : hunks) {
            for (DiffLine line : hunk.lines()) {
                if (line.onNewSide()) {
                    result.add(line.newLine());
                }
            }
        }
        return result;
    }

    public int addedCount() {
        return (int) hunks.stream().flatMap(h -> h.lines().stream()).filter(l -> l.type() == DiffLine.Type.ADDED).count();
    }

    public int removedCount() {
        return (int) hunks.stream().flatMap(h -> h.lines().stream()).filter(l -> l.type() == DiffLine.Type.REMOVED).count();
    }
}
