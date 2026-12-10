package dev.reviewbot.review;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.context.SymbolExtractor;
import dev.reviewbot.diff.DiffParser;
import dev.reviewbot.diff.FileDiff;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Direct tests for the lenient model-output parser, diff batching and changed-symbol extraction. */
class ParsingAndBatchingTest {

    private static final ObjectMapper M = new ObjectMapper();

    @Test
    void findingParserIsLenientAboutWhatModelsReturn() throws Exception {
        List<Finding> found = FindingParser.parse(M.readTree("""
                {"findings":[
                  {"path":" src/A.java ","line":"12","severity":"MAJOR","category":"security","title":"t","body":"b",
                   "suggestion":"fixed();"},
                  {"path":"src/B.java","line":3,"severity":"urgent","category":"vibes","suggestion":{"code":"x"},
                   "models":["a","b"]},
                  {"path":"","line":4},
                  {"path":"src/C.java","line":0},
                  {"path":"src/D.java"}
                ]}
                """), "claude");

        assertThat(found).hasSize(2);
        Finding a = found.get(0);
        assertThat(a.path()).isEqualTo("src/A.java");
        assertThat(a.line()).isEqualTo(12);
        assertThat(a.severity()).isEqualTo(Severity.MAJOR);
        assertThat(a.category()).isEqualTo(Category.SECURITY);
        assertThat(a.suggestion()).isEqualTo("fixed();");
        assertThat(a.models()).containsExactly("claude");
        Finding b = found.get(1);
        assertThat(b.category()).isEqualTo(Category.MAINTAINABILITY);
        assertThat(b.suggestion()).isNull();
        assertThat(b.models()).containsExactly("a", "b");

        assertThat(FindingParser.parse(M.readTree("[{\"path\":\"x\",\"line\":1}]"), null)).hasSize(1);
        assertThat(FindingParser.parse(M.readTree("{\"findings\":\"none\"}"), "m")).isEmpty();
        assertThat(FindingParser.parse(null, "m")).isEmpty();
    }

    @Test
    void summaryParserStripsFencesAndAcceptsSinglePaths() throws Exception {
        PrSummary s = FindingParser.parseSummary(M.readTree("""
                {"overview":"o","walkthrough":[{"path":"a.java","summary":"x"},{"paths":["b","c"],"summary":"y"}],
                 "highlights":[{"kind":"new_feature","text":"New"},{"text":"  "}],
                 "sequence_diagram":"```mermaid\\nsequenceDiagram\\n  A->>B: hi\\n```",
                 "risk":"low","effort":2}
                """), "m");
        assertThat(s.walkthrough()).extracting(PrSummary.FileChange::paths)
                .containsExactly(List.of("a.java"), List.of("b", "c"));
        assertThat(s.highlights()).hasSize(1);
        assertThat(s.sequenceDiagram()).isEqualTo("sequenceDiagram\n  A->>B: hi");
        assertThat(s.effort()).isEqualTo(2);
    }

    @Test
    void batchesStayWithinTheBudgetAndKeepEveryFile() {
        StringBuilder diff = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            diff.append("diff --git a/F").append(i).append(".java b/F").append(i).append(".java\n")
                    .append("--- a/F").append(i).append(".java\n+++ b/F").append(i).append(".java\n")
                    .append("@@ -1,1 +1,40 @@\n class F").append(i).append(" {\n");
            for (int j = 0; j < 39; j++) {
                diff.append("+    int field").append(j).append(" = ").append(j).append("; // padding padding\n");
            }
        }
        List<FileDiff> files = DiffParser.parse(diff.toString());

        List<FileBatcher.Batch> batches = FileBatcher.batch(files, 1000); // ~4000 characters
        assertThat(batches.size()).isGreaterThan(1);
        assertThat(batches.stream().flatMap(b -> b.files().stream()).toList()).containsExactlyElementsOf(files);
        assertThat(batches).allSatisfy(b -> assertThat(b.renderedDiff().length()).isLessThanOrEqualTo(4000 + 100));
        assertThat(FileBatcher.batch(files, 1_000_000)).hasSize(1);
        assertThat(FileBatcher.batch(List.of(), 1000)).isEmpty();
    }

    @Test
    void changedSymbolsComeFromAddedOrRemovedDefinitionsOnly() {
        List<FileDiff> files = DiffParser.parse("""
                diff --git a/a.java b/a.java
                --- a/a.java
                +++ b/a.java
                @@ -1,4 +1,6 @@
                 class Unchanged {
                -    public void oldName(int x) {
                +    public List<String> loadUsers(int x) {
                +    record UserRow(String id) {}
                     private void contextOnly() {
                +    public String toString() {
                 }
                diff --git a/b.ts b/b.ts
                --- a/b.ts
                +++ b/b.ts
                @@ -1,1 +1,2 @@
                 x
                +export const fetchOrders = async (id) => api.get(id);
                """);

        assertThat(SymbolExtractor.changedSymbols(files, 10))
                .containsExactly("oldName", "loadUsers", "UserRow", "fetchOrders");
        assertThat(SymbolExtractor.changedSymbols(files, 2)).hasSize(2);
    }
}
