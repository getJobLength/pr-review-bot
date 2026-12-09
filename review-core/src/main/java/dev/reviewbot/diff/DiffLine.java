package dev.reviewbot.diff;

/**
 * One line of a hunk.
 *
 * @param oldLine line number in the old file, or 0 for added lines
 * @param newLine line number in the new file, or 0 for removed lines
 */
public record DiffLine(Type type, int oldLine, int newLine, String text) {

    public enum Type { CONTEXT, ADDED, REMOVED }

    public boolean onNewSide() {
        return type != Type.REMOVED;
    }
}
