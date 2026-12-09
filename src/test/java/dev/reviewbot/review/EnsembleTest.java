package dev.reviewbot.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.context.RepoGuidelines;
import dev.reviewbot.llm.JsonSchema;
import dev.reviewbot.llm.LlmException;
import dev.reviewbot.llm.LlmProvider;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class EnsembleTest {

    private static final ObjectMapper M = new ObjectMapper();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final FindingMerger merger = new FindingMerger();

    @AfterEach
    void close() {
        executor.close();
    }

    private static Finding f(String path, int line, Severity sev, String title, String body, String model) {
        return new Finding(path, line, sev, Category.BUG, title, body, null, List.of(model));
    }

    @Test
    void mergesSimilarFindingsOnNearbyLinesKeepingHighestSeverity() {
        List<Finding> a = List.of(
                f("A.java", 10, Severity.MINOR, "Possible null pointer dereference of user", "user may be null here", "claude"),
                f("A.java", 50, Severity.MAJOR, "SQL injection in query", "Concatenated id into SQL", "claude"));
        List<Finding> b = List.of(
                f("A.java", 12, Severity.MAJOR, "Null pointer dereference: user can be null", "getName() on a null user", "gpt"),
                f("B.java", 10, Severity.MINOR, "Possible null pointer dereference of user", "same text, other file", "gpt"));
        List<Finding> c = List.of(
                f("A.java", 49, Severity.CRITICAL, "SQL injection in user query", "Use a prepared statement", "gemini"));

        List<Finding> merged = merger.merge(List.of(a, b, c));

        assertThat(merged).hasSize(3);
        Finding npe = merged.stream().filter(x -> x.path().equals("A.java") && x.line() < 20).findFirst().orElseThrow();
        assertThat(npe.severity()).isEqualTo(Severity.MAJOR);
        assertThat(npe.models()).containsExactly("claude", "gpt");

        Finding sql = merged.stream().filter(x -> x.title().contains("SQL")).findFirst().orElseThrow();
        assertThat(sql.severity()).isEqualTo(Severity.CRITICAL);
        assertThat(sql.line()).isEqualTo(49);
        assertThat(sql.models()).containsExactly("claude", "gemini");

        assertThat(merged).anySatisfy(x -> assertThat(x.path()).isEqualTo("B.java"));
    }

    @Test
    void doesNotMergeDifferentProblemsOnTheSameLine() {
        List<Finding> merged = merger.merge(List.of(
                List.of(f("A.java", 10, Severity.MINOR, "Resource leak: stream never closed", "Use try-with-resources", "a")),
                List.of(f("A.java", 10, Severity.MINOR, "Integer overflow when multiplying sizes", "Use Math.multiplyExact", "b"))));
        assertThat(merged).hasSize(2);
    }

    @Test
    void ensembleRunsAllProvidersToleratesFailuresAndMerges() {
        LlmProvider one = fake("one", findingsJson("A.java", 10, "major", "Off-by-one in loop bound"));
        LlmProvider two = fake("two", findingsJson("A.java", 11, "minor", "Off-by-one in the loop bound"));
        LlmProvider broken = failing("broken");

        EnsembleReviewExecutor ensemble = new EnsembleReviewExecutor(List.of(one, two, broken), null, merger, executor, RepoGuidelines.NONE);
        List<Finding> findings = ensemble.review("sys", "user");

        assertThat(findings).singleElement().satisfies(x -> {
            assertThat(x.severity()).isEqualTo(Severity.MAJOR);
            assertThat(x.models()).containsExactly("one", "two");
        });
        assertThat(ensemble.describe()).isEqualTo("ensemble(one, two, broken)");
    }

    @Test
    void ensembleFailsOnlyWhenEveryProviderFails() {
        EnsembleReviewExecutor ensemble = new EnsembleReviewExecutor(List.of(failing("x"), failing("y")), null, merger, executor, RepoGuidelines.NONE);
        assertThatThrownBy(() -> ensemble.review("s", "u")).isInstanceOf(LlmException.class);
    }

    @Test
    void judgeConsolidatesAndKeepsAttribution() {
        LlmProvider one = fake("one", findingsJson("A.java", 10, "major", "Off-by-one in loop bound"));
        LlmProvider two = fake("two", findingsJson("A.java", 30, "nit", "Rename variable x"));
        AtomicReference<String> judgePrompt = new AtomicReference<>();
        LlmProvider judge = new LlmProvider() {
            @Override
            public String name() {
                return "judge";
            }

            @Override
            public JsonNode completeJson(String system, String user, JsonSchema schema) {
                judgePrompt.set(user);
                return findingsJson("A.java", 10, "critical", "Off-by-one in loop bound");
            }
        };

        EnsembleReviewExecutor ensemble = new EnsembleReviewExecutor(List.of(one, two), judge, merger, executor, RepoGuidelines.NONE);
        List<Finding> findings = ensemble.review("sys", "the diff");

        assertThat(judgePrompt.get()).contains("the diff").contains("Rename variable x").contains("Candidate findings");
        assertThat(findings).singleElement().satisfies(x -> {
            assertThat(x.severity()).isEqualTo(Severity.CRITICAL);
            assertThat(x.models()).containsExactly("one");
        });
        assertThat(ensemble.describe()).endsWith("+ judge judge");
    }

    @Test
    void judgeFailureFallsBackToMergedFindings() {
        LlmProvider one = fake("one", findingsJson("A.java", 10, "major", "Off-by-one in loop bound"));
        EnsembleReviewExecutor ensemble = new EnsembleReviewExecutor(List.of(one), failing("judge"), merger, executor, RepoGuidelines.NONE);
        assertThat(ensemble.review("s", "u")).hasSize(1);
    }

    static JsonNode findingsJson(String path, int line, String severity, String title) {
        try {
            return M.readTree("""
                    {"findings":[{"path":"%s","line":%d,"severity":"%s","category":"bug","title":"%s","body":"details","suggestion":null}]}
                    """.formatted(path, line, severity, title));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static LlmProvider fake(String name, JsonNode answer) {
        return new LlmProvider() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public JsonNode completeJson(String system, String user, JsonSchema schema) {
                return answer;
            }
        };
    }

    static LlmProvider failing(String name) {
        return new LlmProvider() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public JsonNode completeJson(String system, String user, JsonSchema schema) {
                throw new LlmException(name, 500, true, "boom", null);
            }
        };
    }
}
