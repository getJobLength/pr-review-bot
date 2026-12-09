package dev.reviewbot.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.reviewbot.diff.DiffParser;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.review.Category;
import dev.reviewbot.review.Finding;
import dev.reviewbot.review.Severity;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ReportParserTest {

    @Test
    void readsCheckstyle() {
        List<AnalyzerFinding> found = ReportParser.parse("""
                <?xml version="1.0" encoding="UTF-8"?>
                <checkstyle version="10.12.0">
                  <file name="/work/src/main/java/A.java">
                    <error line="3" column="5" severity="warning" message="'x' is a magic number."
                           source="com.puppycrawl.tools.checkstyle.checks.coding.MagicNumberCheck"/>
                    <error line="7" severity="error" message="Line is longer than 120 characters."
                           source="com.puppycrawl.tools.checkstyle.checks.sizes.LineLengthCheck"/>
                  </file>
                </checkstyle>
                """);
        assertThat(found).containsExactly(
                new AnalyzerFinding("Checkstyle", "MagicNumber", "/work/src/main/java/A.java", 3, Severity.NIT,
                        Category.STYLE, "'x' is a magic number."),
                new AnalyzerFinding("Checkstyle", "LineLength", "/work/src/main/java/A.java", 7, Severity.MINOR,
                        Category.STYLE, "Line is longer than 120 characters."));
    }

    @Test
    void readsPmd() {
        List<AnalyzerFinding> found = ReportParser.parse("""
                <?xml version="1.0" encoding="UTF-8"?>
                <pmd xmlns="http://pmd.sourceforge.net/report/2.0.0" version="7.0.0">
                  <file name="src/main/java/A.java">
                    <violation beginline="12" endline="12" rule="CloseResource" ruleset="Error Prone" priority="3">
                      Ensure that resources like this Connection object are closed after use
                    </violation>
                    <violation beginline="20" rule="HardCodedCryptoKey" ruleset="Security" priority="1">Hard coded key</violation>
                  </file>
                </pmd>
                """);
        assertThat(found).containsExactly(
                new AnalyzerFinding("PMD", "CloseResource", "src/main/java/A.java", 12, Severity.MINOR, Category.BUG,
                        "Ensure that resources like this Connection object are closed after use"),
                new AnalyzerFinding("PMD", "HardCodedCryptoKey", "src/main/java/A.java", 20, Severity.MAJOR,
                        Category.SECURITY, "Hard coded key"));
    }

    @Test
    void readsSpotBugsUsingTheBugsOwnSourceLine() {
        List<AnalyzerFinding> found = ReportParser.parse("""
                <BugCollection version="4.8.3">
                  <BugInstance type="NP_NULL_ON_SOME_PATH" priority="1" category="CORRECTNESS">
                    <ShortMessage>Possible null pointer dereference</ShortMessage>
                    <LongMessage>Possible null pointer dereference of u in com.acme.A.find(String)</LongMessage>
                    <Class classname="com.acme.A">
                      <SourceLine classname="com.acme.A" start="1" end="40" sourcepath="com/acme/A.java"/>
                    </Class>
                    <SourceLine classname="com.acme.A" start="17" end="17" sourcepath="com/acme/A.java" primary="true"/>
                  </BugInstance>
                  <BugInstance type="SE_BAD_FIELD" priority="3" category="BAD_PRACTICE">
                    <ShortMessage>Non-serializable field</ShortMessage>
                  </BugInstance>
                </BugCollection>
                """);
        assertThat(found).containsExactly(new AnalyzerFinding("SpotBugs", "NP_NULL_ON_SOME_PATH", "com/acme/A.java", 17,
                Severity.MAJOR, Category.BUG, "Possible null pointer dereference of u in com.acme.A.find(String)"));
    }

    @Test
    void readsSarifFromAnyTool() {
        List<AnalyzerFinding> found = ReportParser.parse("""
                {"version":"2.1.0","runs":[{"tool":{"driver":{"name":"Semgrep"}},"results":[
                  {"ruleId":"java.lang.security.sqli","level":"error","message":{"text":"SQL injection"},
                   "locations":[{"physicalLocation":{"artifactLocation":{"uri":"file:///work/src/A%20B.java"},
                                 "region":{"startLine":9}}}]},
                  {"ruleId":"no-location","message":{"text":"ignored"}},
                  {"ruleId":"style.naming","level":"note","message":{"text":"Bad name"},
                   "locations":[{"physicalLocation":{"artifactLocation":{"uri":"src/B.java"},"region":{"startLine":2}}}]}
                ]}]}
                """);
        assertThat(found).containsExactly(
                new AnalyzerFinding("Semgrep", "java.lang.security.sqli", "/work/src/A B.java", 9, Severity.MAJOR,
                        Category.SECURITY, "SQL injection"),
                new AnalyzerFinding("Semgrep", "style.naming", "src/B.java", 2, Severity.NIT, Category.STYLE, "Bad name"));
    }

    @Test
    void rejectsUnknownContentAndExternalEntities() {
        assertThatThrownBy(() -> ReportParser.parse("hello")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ReportParser.parse("<html/>")).hasMessageContaining("Unsupported");
        assertThatThrownBy(() -> ReportParser.parse("""
                <?xml version="1.0"?>
                <!DOCTYPE checkstyle [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>
                <checkstyle><file name="&xxe;"/></checkstyle>
                """)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reportFilesAreFoundByGlobAndPathsMadeRelative(@TempDir Path root) throws Exception {
        Path target = Files.createDirectories(root.resolve("module/target"));
        Files.writeString(target.resolve("pmd.xml"), """
                <pmd><file name="%s"><violation beginline="2" rule="R" ruleset="Best Practices" priority="3">m</violation></file></pmd>
                """.formatted(root.resolve("module/src/main/java/A.java").toString().replace('\\', '/')));
        Files.writeString(target.resolve("broken.sarif"), "{not json");
        Files.writeString(root.resolve("other.xml"), "<checkstyle/>");

        ReportFileAnalyzer analyzer = new ReportFileAnalyzer(root, List.of("**/target/pmd.xml", "**/*.sarif"));

        assertThat(analyzer.reports()).hasSize(2);
        assertThat(analyzer.analyze(null)).singleElement()
                .satisfies(f -> assertThat(f.path()).isEqualTo("module/src/main/java/A.java"));
    }

    @Test
    void pathsMatchBySuffixAndOnlyAddedLinesCount() {
        List<FileDiff> diff = DiffParser.parse("""
                diff --git a/svc/src/main/java/com/acme/A.java b/svc/src/main/java/com/acme/A.java
                --- a/svc/src/main/java/com/acme/A.java
                +++ b/svc/src/main/java/com/acme/A.java
                @@ -1,2 +1,3 @@
                 class A {
                +  int x;
                 }
                """);
        assertThat(StaticAnalysisStage.matchPath("com/acme/A.java", diff)).contains("svc/src/main/java/com/acme/A.java");
        assertThat(StaticAnalysisStage.matchPath("/ci/ws/svc/src/main/java/com/acme/A.java", diff)).isPresent();
        assertThat(StaticAnalysisStage.matchPath("acme/B.java", diff)).isEmpty();

        StaticAnalyzer tool = new StaticAnalyzer() {
            @Override
            public String name() {
                return "t";
            }

            @Override
            public List<AnalyzerFinding> analyze(dev.reviewbot.context.ReviewContext context) {
                return List.of(new AnalyzerFinding("PMD", "R", "com/acme/A.java", 2, Severity.MAJOR, Category.BUG, "added"),
                        new AnalyzerFinding("PMD", "R", "com/acme/A.java", 1, Severity.MAJOR, Category.BUG, "context"));
            }
        };
        StaticAnalysisStage stage = new StaticAnalysisStage(List.of(tool), 1);
        StaticAnalysisStage.Run run = stage.run(null, diff, StaticAnalysisRules.defaults(Severity.MINOR));
        assertThat(run.results()).extracting(AnalyzerFinding::message).containsExactly("added");

        StaticAnalysisStage.Merged merged = run.merge(List.of());
        assertThat(merged.findings()).extracting(Finding::path, Finding::line)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("svc/src/main/java/com/acme/A.java", 2));
        assertThat(merged.report()).isEqualTo(new StaticAnalysisReport(Map.of("PMD", 1), 1, 0));

        assertThat(stage.run(null, diff, new StaticAnalysisRules(false, Severity.MINOR, Set.of())).results()).isEmpty();
        assertThat(stage.run(null, diff, new StaticAnalysisRules(true, Severity.MINOR, Set.of("pmd:r"))).results()).isEmpty();
    }
}
