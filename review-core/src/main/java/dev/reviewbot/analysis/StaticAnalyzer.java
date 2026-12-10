package dev.reviewbot.analysis;

import dev.reviewbot.context.ReviewContext;
import java.util.List;

/**
 * A source of static analysis results for a review. Implementations may run a tool or read reports a build already
 * wrote ({@link ReportFileAnalyzer}). Failures should be logged and give an empty list; they must not stop a review.
 */
public interface StaticAnalyzer {

    String name();

    List<AnalyzerFinding> analyze(ReviewContext context);
}
