package dev.reviewbot.diff;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses git-style unified diffs (as returned by Bitbucket's {@code /pullrequests/{id}/diff}) into files, hunks and
 * lines with old/new line numbers.
 */
public final class DiffParser {

    private static final Pattern HUNK = Pattern.compile("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@ ?(.*)$");
    private static final String DEV_NULL = "/dev/null";

    private DiffParser() {}

    public static List<FileDiff> parse(String diff) {
        List<FileDiff> files = new ArrayList<>();
        if (diff == null || diff.isEmpty()) {
            return files;
        }
        String[] lines = diff.replace("\r\n", "\n").split("\n", -1);
        FileBuilder current = null;
        int i = 0;
        while (i < lines.length) {
            String line = lines[i];
            if (line.startsWith("diff --git ")) {
                if (current != null) {
                    files.add(current.build());
                }
                current = new FileBuilder();
                parseDiffGitLine(line.substring("diff --git ".length()), current);
                i++;
            } else if (current == null && line.startsWith("--- ")) {
                // Plain unified diff without a "diff --git" header.
                current = new FileBuilder();
                current.oldPath = stripPrefix(line.substring(4));
                i++;
            } else if (current == null) {
                i++;
            } else if (line.startsWith("--- ") && current.hunks.isEmpty()) {
                String p = stripPrefix(line.substring(4));
                if (DEV_NULL.equals(p)) {
                    current.added = true;
                } else {
                    current.oldPath = p;
                }
                i++;
            } else if (line.startsWith("+++ ") && current.hunks.isEmpty()) {
                String p = stripPrefix(line.substring(4));
                if (DEV_NULL.equals(p)) {
                    current.deleted = true;
                } else {
                    current.newPath = p;
                }
                i++;
            } else if (line.startsWith("new file mode")) {
                current.added = true;
                i++;
            } else if (line.startsWith("deleted file mode")) {
                current.deleted = true;
                i++;
            } else if (line.startsWith("rename from ")) {
                current.oldPath = unquote(line.substring("rename from ".length()));
                current.renamed = true;
                i++;
            } else if (line.startsWith("rename to ")) {
                current.newPath = unquote(line.substring("rename to ".length()));
                current.renamed = true;
                i++;
            } else if (line.startsWith("Binary files ") || line.startsWith("GIT binary patch")) {
                current.binary = true;
                i++;
            } else if (line.startsWith("@@")) {
                i = parseHunk(lines, i, current);
            } else {
                i++; // index, mode, similarity lines, etc.
            }
        }
        if (current != null) {
            files.add(current.build());
        }
        return files;
    }

    private static int parseHunk(String[] lines, int start, FileBuilder file) {
        Matcher m = HUNK.matcher(lines[start]);
        if (!m.matches()) {
            return start + 1;
        }
        int oldStart = Integer.parseInt(m.group(1));
        int oldCount = m.group(2) == null ? 1 : Integer.parseInt(m.group(2));
        int newStart = Integer.parseInt(m.group(3));
        int newCount = m.group(4) == null ? 1 : Integer.parseInt(m.group(4));
        String header = m.group(5) == null ? "" : m.group(5).strip();

        List<DiffLine> hunkLines = new ArrayList<>();
        int oldLine = oldStart;
        int newLine = newStart;
        int oldRemaining = oldCount;
        int newRemaining = newCount;
        int i = start + 1;
        while (i < lines.length && (oldRemaining > 0 || newRemaining > 0)) {
            String line = lines[i];
            if (line.startsWith("\\")) { // "\ No newline at end of file"
                i++;
                continue;
            }
            if (line.startsWith("diff --git ") || line.startsWith("@@")) {
                break;
            }
            char c = line.isEmpty() ? ' ' : line.charAt(0);
            String text = line.isEmpty() ? "" : line.substring(1);
            switch (c) {
                case '+' -> {
                    hunkLines.add(new DiffLine(DiffLine.Type.ADDED, 0, newLine++, text));
                    newRemaining--;
                }
                case '-' -> {
                    hunkLines.add(new DiffLine(DiffLine.Type.REMOVED, oldLine++, 0, text));
                    oldRemaining--;
                }
                case ' ' -> {
                    hunkLines.add(new DiffLine(DiffLine.Type.CONTEXT, oldLine++, newLine++, text));
                    oldRemaining--;
                    newRemaining--;
                }
                default -> {
                    // Unexpected line: stop the hunk here.
                    oldRemaining = 0;
                    newRemaining = 0;
                    continue;
                }
            }
            i++;
        }
        // A trailing "\ No newline" marker after the last counted line.
        while (i < lines.length && lines[i].startsWith("\\")) {
            i++;
        }
        file.hunks.add(new Hunk(oldStart, oldCount, newStart, newCount, header, hunkLines));
        return i;
    }

    private static void parseDiffGitLine(String rest, FileBuilder file) {
        // "a/path b/path" — ambiguous when paths contain " b/"; ---/+++ or rename lines override this later.
        String a;
        String b;
        if (rest.startsWith("\"")) {
            int end = closingQuote(rest);
            a = rest.substring(0, end + 1);
            b = rest.substring(end + 1).strip();
        } else {
            int split = rest.indexOf(" b/");
            int mid = (rest.length() - 1) / 2;
            if (rest.length() % 2 == 1 && rest.charAt(mid) == ' ' && rest.substring(2, mid).equals(rest.substring(mid + 3))) {
                split = mid; // identical old/new path, possibly containing " b/"
            }
            if (split < 0) {
                a = rest;
                b = rest;
            } else {
                a = rest.substring(0, split);
                b = rest.substring(split + 1);
            }
        }
        file.oldPath = stripPrefix(a);
        file.newPath = stripPrefix(b);
    }

    private static int closingQuote(String s) {
        for (int i = 1; i < s.length(); i++) {
            if (s.charAt(i) == '\\') {
                i++;
            } else if (s.charAt(i) == '"') {
                return i;
            }
        }
        return s.length() - 1;
    }

    static String stripPrefix(String raw) {
        String p = unquote(raw.strip());
        int tab = p.indexOf('\t'); // "--- a/file\t2024-01-01 ..." timestamps
        if (tab >= 0) {
            p = p.substring(0, tab);
        }
        if (p.startsWith("a/") || p.startsWith("b/")) {
            p = p.substring(2);
        }
        return p;
    }

    static String unquote(String s) {
        if (s.length() < 2 || !s.startsWith("\"") || !s.endsWith("\"")) {
            return s;
        }
        String inner = s.substring(1, s.length() - 1);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < inner.length(); i++) {
            char c = inner.charAt(i);
            if (c == '\\' && i + 1 < inner.length()) {
                char n = inner.charAt(++i);
                switch (n) {
                    case 'n' -> out.append('\n');
                    case 't' -> out.append('\t');
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    default -> out.append('\\').append(n); // octal escapes are left as-is
                }
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static final class FileBuilder {
        String oldPath;
        String newPath;
        boolean added;
        boolean deleted;
        boolean renamed;
        boolean binary;
        final List<Hunk> hunks = new ArrayList<>();

        FileDiff build() {
            FileDiff.Status status;
            if (added) {
                status = FileDiff.Status.ADDED;
            } else if (deleted) {
                status = FileDiff.Status.DELETED;
            } else if (renamed || (oldPath != null && newPath != null && !oldPath.equals(newPath))) {
                status = FileDiff.Status.RENAMED;
            } else {
                status = FileDiff.Status.MODIFIED;
            }
            String o = oldPath != null ? oldPath : newPath;
            String n = newPath != null ? newPath : oldPath;
            return new FileDiff(o, n, status, binary, hunks);
        }
    }
}
