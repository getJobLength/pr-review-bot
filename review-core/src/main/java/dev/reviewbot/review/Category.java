package dev.reviewbot.review;

import java.util.Locale;

/** What kind of problem a finding describes. */
public enum Category {
    BUG, SECURITY, PERFORMANCE, MAINTAINABILITY, STYLE;

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** Lenient parse; unknown values become {@link #MAINTAINABILITY}. */
    public static Category parse(String value) {
        if (value == null) {
            return MAINTAINABILITY;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return MAINTAINABILITY;
        }
    }
}
