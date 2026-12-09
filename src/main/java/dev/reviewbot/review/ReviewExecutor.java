package dev.reviewbot.review;

import java.util.List;

/** Produces findings for one review prompt using one or more models (see {@code reviewbot.review.strategy}). */
public interface ReviewExecutor {

    List<Finding> review(String system, String user);

    /** Human-readable description for the summary footer, for example {@code ensemble(a, b) + judge c}. */
    String describe();
}
