package dev.reviewbot.analysis;

import dev.reviewbot.review.Category;
import dev.reviewbot.review.Severity;

/**
 * One result of a static analysis tool (Checkstyle, PMD, SpotBugs, or anything that writes SARIF).
 *
 * @param tool     tool name as reported, for example "Checkstyle" or "PMD"
 * @param rule     rule id, for example "UnusedPrivateField"
 * @param path     file path as written in the report (absolute, workspace-relative or source-root-relative)
 * @param line     1-based line, or 0 when the tool gave none
 * @param severity mapped onto the bot's severities
 * @param category mapped onto the bot's categories
 * @param message  the tool's message
 */
public record AnalyzerFinding(String tool, String rule, String path, int line, Severity severity, Category category,
        String message) {

    public AnalyzerFinding {
        tool = tool == null || tool.isBlank() ? "analyzer" : tool.strip();
        rule = rule == null ? "" : rule.strip();
        path = path == null ? "" : path.strip().replace('\\', '/');
        severity = severity == null ? Severity.MINOR : severity;
        category = category == null ? Category.MAINTAINABILITY : category;
        message = message == null ? "" : message.strip().replaceAll("\\s+", " ");
    }

    public AnalyzerFinding withPath(String newPath) {
        return new AnalyzerFinding(tool, rule, newPath, line, severity, category, message);
    }
}
