package dev.reviewbot.analysis;

import dev.reviewbot.context.ReviewContext;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads the reports that Checkstyle, PMD, SpotBugs or any SARIF-writing tool left in the workspace, for example
 * {@code target/checkstyle-result.xml}, {@code target/pmd.xml}, {@code target/spotbugsXml.xml} or {@code *.sarif}.
 * Paths in the reports are made relative to {@code root} where possible.
 */
public class ReportFileAnalyzer implements StaticAnalyzer {

    private static final Logger log = LoggerFactory.getLogger(ReportFileAnalyzer.class);
    private static final long MAX_REPORT_BYTES = 20L * 1024 * 1024;
    private static final int MAX_DEPTH = 12;

    private final Path root;
    private final List<PathMatcher> matchers;

    /** @param globs report locations relative to {@code root}, for example {@code ** /target/pmd.xml} */
    public ReportFileAnalyzer(Path root, List<String> globs) {
        this.root = root.toAbsolutePath().normalize();
        this.matchers = globs.stream().filter(g -> !g.isBlank())
                .map(g -> FileSystems.getDefault().getPathMatcher("glob:" + g.strip())).toList();
    }

    @Override
    public String name() {
        return "reports";
    }

    @Override
    public List<AnalyzerFinding> analyze(ReviewContext context) {
        List<AnalyzerFinding> all = new ArrayList<>();
        for (Path report : reports()) {
            try {
                if (Files.size(report) > MAX_REPORT_BYTES) {
                    log.warn("Skipping static analysis report {}: larger than {} bytes", report, MAX_REPORT_BYTES);
                    continue;
                }
                List<AnalyzerFinding> found = ReportParser.parse(Files.readString(report));
                found.forEach(f -> all.add(f.withPath(relativize(f.path()))));
                log.info("Read {} result(s) from {}", found.size(), root.relativize(report));
            } catch (IOException | RuntimeException e) {
                log.warn("Skipping static analysis report {}: {}", report, e.getMessage());
            }
        }
        return all;
    }

    List<Path> reports() {
        if (matchers.isEmpty() || !Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(root, MAX_DEPTH)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> {
                        Path rel = root.relativize(p);
                        return matchers.stream().anyMatch(m -> m.matches(rel));
                    })
                    .sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String relativize(String path) {
        if (path.isEmpty()) {
            return path;
        }
        try {
            Path p = Path.of(path);
            if (p.isAbsolute() && p.normalize().startsWith(root)) {
                return root.relativize(p.normalize()).toString().replace('\\', '/');
            }
        } catch (RuntimeException e) {
            // not a path on this system (for example a Windows path in a Linux report): keep it as written
        }
        return path.startsWith("./") ? path.substring(2) : path;
    }
}
