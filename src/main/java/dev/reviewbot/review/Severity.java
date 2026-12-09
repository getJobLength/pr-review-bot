package dev.reviewbot.review;

import java.util.Locale;

/** Finding severity, ordered from most to least important. */
public enum Severity {
    CRITICAL, MAJOR, MINOR, NIT;

    /** True when this severity is at least as important as {@code other}. */
    public boolean atLeast(Severity other) {
        return ordinal() <= other.ordinal();
    }

    public String label() {
        return name().toLowerCase(Locale.ROOT);
    }

    public String emoji() {
        return switch (this) {
            case CRITICAL -> "🛑";
            case MAJOR -> "⚠️";
            case MINOR -> "💡";
            case NIT -> "🧹";
        };
    }

    /** Lenient parse; unknown values become {@link #MINOR}. */
    public static Severity parse(String value) {
        if (value == null) {
            return MINOR;
        }
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return MINOR;
        }
    }
}
