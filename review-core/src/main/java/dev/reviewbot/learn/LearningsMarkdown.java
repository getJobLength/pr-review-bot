package dev.reviewbot.learn;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Learnings as a Markdown list, one per line, so they can be stored in a document people can read and edit (for
 * example a GitHub issue):
 *
 * <pre>- `L3f2a1c` Prefer constructor injection. _(path: `src/**`; @alice, PR #12)_</pre>
 */
public final class LearningsMarkdown {

    private static final Pattern LINE = Pattern.compile("^\\s*[-*] `(L[0-9a-zA-Z]+)` (.+?)(?: _\\((.*)\\)_)?\\s*$");
    /** A bullet someone added by hand, without an id. */
    private static final Pattern PLAIN = Pattern.compile("^\\s*[-*]\\s+(.+?)(?: _\\((.*)\\)_)?\\s*$");
    private static final Pattern PATH =Pattern.compile("path: `([^`]+)`");
    private static final Pattern AUTHOR = Pattern.compile("@([\\w.\\-\\[\\]]+)");

    private LearningsMarkdown() {}

    public static List<Learning> parse(String markdown) {
        List<Learning> list = new ArrayList<>();
        if (markdown == null) {
            return list;
        }
        for (String line : markdown.split("\\R")) {
            Matcher m = LINE.matcher(line);
            String id;
            String text;
            String meta;
            if (m.matches()) {
                id = m.group(1);
                text = m.group(2);
                meta = m.group(3) == null ? "" : m.group(3);
            } else {
                Matcher plain = PLAIN.matcher(line);
                if (!plain.matches() || plain.group(1).isBlank()) {
                    continue;
                }
                text = plain.group(1);
                meta = plain.group(2) == null ? "" : plain.group(2);
                // Stable, so "forget" works before the bot has rewritten the list with ids.
                id = String.format("L%06x", text.strip().hashCode() & 0xffffff);
            }
            Matcher path = PATH.matcher(meta);
            Matcher author = AUTHOR.matcher(meta.replaceAll("path: `[^`]*`", ""));
            String source = meta.contains(", ") ? meta.substring(meta.lastIndexOf(", ") + 2) : "";
            list.add(new Learning(id, text, path.find() ? path.group(1) : null,
                    author.find() ? author.group(1) : "", source));
        }
        return list;
    }

    public static String line(Learning l) {
        List<String> meta = new ArrayList<>();
        if (l.path() != null) {
            meta.add("path: `" + l.path().replace("`", "") + "`");
        }
        String who = (l.author().isEmpty() ? "" : "@" + l.author()) + (l.source().isEmpty() ? "" : ", " + l.source());
        if (!who.isEmpty()) {
            meta.add(who.startsWith(", ") ? who.substring(2) : who);
        }
        return "- `" + l.id() + "` " + l.text().replace("_(", "(") + (meta.isEmpty() ? "" : " _(" + String.join("; ", meta) + ")_");
    }

    public static String render(List<Learning> learnings) {
        StringBuilder sb = new StringBuilder();
        learnings.forEach(l -> sb.append(line(l)).append('\n'));
        return sb.toString();
    }
}
