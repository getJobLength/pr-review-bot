package dev.reviewbot.review;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * One review comment anchored to a line on the new side of the diff.
 *
 * @param models names of the providers that reported this finding (more than one after an ensemble merge)
 */
public record Finding(
        String path,
        int line,
        Severity severity,
        Category category,
        String title,
        String body,
        String suggestion,
        List<String> models) {

    public Finding {
        Objects.requireNonNull(path, "path");
        severity = severity == null ? Severity.MINOR : severity;
        category = category == null ? Category.MAINTAINABILITY : category;
        title = title == null ? "" : title.strip();
        body = body == null ? "" : body.strip();
        suggestion = suggestion == null || suggestion.isBlank() ? null : suggestion;
        models = models == null ? List.of() : List.copyOf(models);
    }

    public Finding withLine(int newLine) {
        return new Finding(path, newLine, severity, category, title, body, suggestion, models);
    }

    public Finding withModels(List<String> newModels) {
        return new Finding(path, line, severity, category, title, body, suggestion, newModels);
    }

    /** Stable identity used to avoid re-posting the same comment on a later run (line numbers shift, so they are excluded). */
    public String fingerprint() {
        String normalized = (path + "|" + category.label() + "|" + title).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9|/._-]+", " ").strip();
        return Integer.toHexString(normalized.hashCode());
    }
}
