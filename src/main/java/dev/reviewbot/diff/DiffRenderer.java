package dev.reviewbot.diff;

/**
 * Renders a file diff for the model with explicit new-file line numbers, so the model can reference lines exactly.
 *
 * <pre>
 *  NEW | +/- | code
 *   12 |  +  | added line
 *      |  -  | removed line
 *   13 |     | context line
 * </pre>
 */
public final class DiffRenderer {

    private DiffRenderer() {}

    public static String render(FileDiff file) {
        return render(file, Integer.MAX_VALUE);
    }

    /** Renders at most {@code maxChars} characters, cutting at hunk/line boundaries and noting the truncation. */
    public static String render(FileDiff file, int maxChars) {
        StringBuilder sb = new StringBuilder();
        sb.append("### File: ").append(file.path());
        switch (file.status()) {
            case ADDED -> sb.append(" (new file)");
            case DELETED -> sb.append(" (deleted)");
            case RENAMED -> sb.append(" (renamed from ").append(file.oldPath()).append(')');
            case MODIFIED -> { }
        }
        sb.append('\n');
        if (file.binary()) {
            return sb.append("(binary file, not shown)\n").toString();
        }
        boolean truncated = false;
        outer:
        for (Hunk hunk : file.hunks()) {
            String header = hunk.headerLine() + "\n";
            if (sb.length() + header.length() > maxChars) {
                truncated = true;
                break;
            }
            sb.append(header);
            for (DiffLine line : hunk.lines()) {
                String rendered = renderLine(line);
                if (sb.length() + rendered.length() > maxChars) {
                    truncated = true;
                    break outer;
                }
                sb.append(rendered);
            }
        }
        if (truncated) {
            sb.append("... (diff truncated to fit the review budget)\n");
        }
        return sb.toString();
    }

    private static String renderLine(DiffLine line) {
        String number = line.onNewSide() ? String.valueOf(line.newLine()) : "";
        String marker = switch (line.type()) {
            case ADDED -> "+";
            case REMOVED -> "-";
            case CONTEXT -> " ";
        };
        return String.format("%6s |%s| %s%n", number, marker, line.text()).replace("\r\n", "\n");
    }
}
