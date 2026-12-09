package dev.reviewbot.diff;

import static org.assertj.core.api.Assertions.assertThat;

import dev.reviewbot.TestSupport;
import dev.reviewbot.review.Category;
import dev.reviewbot.review.Finding;
import dev.reviewbot.review.Severity;
import java.util.List;
import org.junit.jupiter.api.Test;

class LineValidatorTest {

    private static final String PATH = "src/main/java/com/acme/UserService.java";
    private final List<FileDiff> diff = DiffParser.parse(TestSupport.resource("/diffs/simple.diff"));
    private final LineValidator validator = new LineValidator(diff, 5);

    private static Finding at(String path, int line) {
        return new Finding(path, line, Severity.MAJOR, Category.BUG, "t", "b", null, List.of("m"));
    }

    @Test
    void keepsAddedAndContextLines() {
        assertThat(validator.validate(at(PATH, 13))).get().extracting(Finding::line).isEqualTo(13);
        assertThat(validator.validate(at(PATH, 17))).get().extracting(Finding::line).isEqualTo(17);
    }

    @Test
    void snapsToNearestAddedLineWithinDistance() {
        assertThat(validator.validate(at(PATH, 19))).get().extracting(Finding::line).isEqualTo(16);
        assertThat(validator.validate(at(PATH, 9))).get().extracting(Finding::line).isEqualTo(13);
    }

    @Test
    void dropsLinesTooFarAwayAndUnknownFiles() {
        assertThat(validator.validate(at(PATH, 40))).isEmpty();
        assertThat(validator.validate(at("src/Other.java", 13))).isEmpty();
    }

    @Test
    void normalizesGitPrefixesAndLeadingSlash() {
        assertThat(validator.validate(at("b/" + PATH, 14))).get().extracting(Finding::path).isEqualTo(PATH);
        assertThat(validator.validate(at("/" + PATH, 14))).get().extracting(Finding::path).isEqualTo(PATH);
        assertThat(validator.validate(at("./" + PATH, 14))).isPresent();
    }

    @Test
    void doesNotAllowCommentsOnDeletedFiles() {
        List<FileDiff> mixed = DiffParser.parse(TestSupport.resource("/diffs/mixed.diff"));
        LineValidator v = new LineValidator(mixed, 5);
        assertThat(v.validate(at("old/Gone.java", 1))).isEmpty();
        assertThat(v.validate(at("img/logo.png", 1))).isEmpty();
        assertThat(v.validate(at("src/B.java", 2))).isPresent();
    }

    @Test
    void pathFilterMatchesGlobs() {
        PathFilter filter = new PathFilter(List.of("**/package-lock.json", "**/*.min.js", "docs/**", "*.lock"));
        assertThat(filter.isIgnored("package-lock.json")).isTrue();
        assertThat(filter.isIgnored("web/package-lock.json")).isTrue();
        assertThat(filter.isIgnored("static/app.min.js")).isTrue();
        assertThat(filter.isIgnored("docs/a/b.md")).isTrue();
        assertThat(filter.isIgnored("sub/Cargo.lock")).isTrue();
        assertThat(filter.isIgnored("src/Main.java")).isFalse();
        assertThat(filter.with(List.of("src/**")).isIgnored("src/Main.java")).isTrue();
    }
}
