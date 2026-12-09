package dev.reviewbot.diff;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.springframework.util.AntPathMatcher;

/** Glob-based path ignore list ({@code **}, {@code *}, {@code ?}). */
public final class PathFilter {

    private final AntPathMatcher matcher = new AntPathMatcher("/");
    private final List<String> patterns;

    public PathFilter(Collection<String> patterns) {
        this.patterns = new ArrayList<>();
        if (patterns != null) {
            for (String p : patterns) {
                if (p != null && !p.isBlank()) {
                    String s = p.strip();
                    this.patterns.add(s.startsWith("/") ? s.substring(1) : s);
                }
            }
        }
    }

    public PathFilter with(Collection<String> more) {
        List<String> all = new ArrayList<>(patterns);
        if (more != null) {
            all.addAll(more);
        }
        return new PathFilter(all);
    }

    public boolean isIgnored(String path) {
        if (path == null) {
            return true;
        }
        String p = path.startsWith("/") ? path.substring(1) : path;
        for (String pattern : patterns) {
            if (matcher.match(pattern, p) || (!pattern.contains("/") && matcher.match(pattern, fileName(p)))) {
                return true;
            }
        }
        return false;
    }

    private static String fileName(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }
}
