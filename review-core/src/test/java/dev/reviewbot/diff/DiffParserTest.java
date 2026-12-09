package dev.reviewbot.diff;

import static org.assertj.core.api.Assertions.assertThat;

import dev.reviewbot.TestSupport;
import java.util.List;
import org.junit.jupiter.api.Test;

class DiffParserTest {

    @Test
    void parsesModifiedFileWithNewSideLineNumbers() {
        List<FileDiff> files = DiffParser.parse(TestSupport.resource("/diffs/simple.diff"));

        assertThat(files).hasSize(2);
        FileDiff java = files.getFirst();
        assertThat(java.path()).isEqualTo("src/main/java/com/acme/UserService.java");
        assertThat(java.status()).isEqualTo(FileDiff.Status.MODIFIED);
        assertThat(java.hunks()).hasSize(1);

        Hunk hunk = java.hunks().getFirst();
        assertThat(hunk.oldStart()).isEqualTo(10);
        assertThat(hunk.newStart()).isEqualTo(10);
        assertThat(hunk.newCount()).isEqualTo(9);
        assertThat(hunk.header()).isEqualTo("public class UserService {");
        assertThat(hunk.lines()).hasSize(10);

        assertThat(java.addedLines()).containsExactly(13, 14, 15, 16);
        assertThat(java.commentableLines()).containsExactly(10, 11, 12, 13, 14, 15, 16, 17, 18);
        assertThat(java.addedCount()).isEqualTo(4);
        assertThat(java.removedCount()).isEqualTo(1);

        DiffLine removed = hunk.lines().get(3);
        assertThat(removed.type()).isEqualTo(DiffLine.Type.REMOVED);
        assertThat(removed.oldLine()).isEqualTo(13);
        assertThat(removed.newLine()).isZero();
        assertThat(hunk.lines().get(1).text()).isEmpty(); // blank context line
    }

    @Test
    void handlesNewDeletedRenamedAndBinaryFiles() {
        List<FileDiff> files = DiffParser.parse(TestSupport.resource("/diffs/mixed.diff"));

        assertThat(files).extracting(FileDiff::path)
                .containsExactly("docs/new.md", "old/Gone.java", "src/B.java", "img/logo.png", "src/Moved.java");

        FileDiff added = files.get(0);
        assertThat(added.status()).isEqualTo(FileDiff.Status.ADDED);
        assertThat(added.addedLines()).containsExactly(1, 2);

        FileDiff deleted = files.get(1);
        assertThat(deleted.status()).isEqualTo(FileDiff.Status.DELETED);
        assertThat(deleted.addedLines()).isEmpty();
        assertThat(deleted.removedCount()).isEqualTo(2);

        FileDiff renamed = files.get(2);
        assertThat(renamed.status()).isEqualTo(FileDiff.Status.RENAMED);
        assertThat(renamed.oldPath()).isEqualTo("src/A.java");
        assertThat(renamed.hunks()).hasSize(2);
        assertThat(renamed.addedLines()).containsExactly(2, 21, 22);
        assertThat(renamed.commentableLines()).contains(20, 23);

        assertThat(files.get(3).binary()).isTrue();
        assertThat(files.get(3).hunks()).isEmpty();

        FileDiff pureRename = files.get(4);
        assertThat(pureRename.status()).isEqualTo(FileDiff.Status.RENAMED);
        assertThat(pureRename.oldPath()).isEqualTo("src/Pure.java");
        assertThat(pureRename.hunks()).isEmpty();
    }

    @Test
    void handlesCrlfAndOmittedCounts() {
        String diff = "diff --git a/x.txt b/x.txt\r\n--- a/x.txt\r\n+++ b/x.txt\r\n@@ -1 +1 @@\r\n-old\r\n+new\r\n";
        FileDiff file = DiffParser.parse(diff).getFirst();
        assertThat(file.addedLines()).containsExactly(1);
        assertThat(file.hunks().getFirst().lines()).extracting(DiffLine::text).containsExactly("old", "new");
    }

    @Test
    void handlesQuotedPathsAndPathsContainingBSlash() {
        String diff = """
                diff --git "a/dir with space/f\\"q.txt" "b/dir with space/f\\"q.txt"
                --- "a/dir with space/f\\"q.txt"
                +++ "b/dir with space/f\\"q.txt"
                @@ -1 +1 @@
                -a
                +b
                diff --git a/x b/y b/x b/y
                index 1..2 100644
                @@ -1 +1 @@
                -a
                +b
                """;
        List<FileDiff> files = DiffParser.parse(diff);
        assertThat(files.get(0).path()).isEqualTo("dir with space/f\"q.txt");
        assertThat(files.get(1).path()).isEqualTo("x b/y");
        assertThat(files.get(1).status()).isEqualTo(FileDiff.Status.MODIFIED);
    }

    @Test
    void emptyInputGivesNoFiles() {
        assertThat(DiffParser.parse("")).isEmpty();
        assertThat(DiffParser.parse(null)).isEmpty();
    }

    @Test
    void rendererShowsNewLineNumbersAndTruncates() {
        FileDiff java = DiffParser.parse(TestSupport.resource("/diffs/simple.diff")).getFirst();
        String rendered = DiffRenderer.render(java);
        assertThat(rendered).startsWith("### File: src/main/java/com/acme/UserService.java\n");
        assertThat(rendered).contains("    13 |+|         String sql");
        assertThat(rendered).contains("       |-|         return repo.findById");
        assertThat(rendered).contains("    17 | |     }");

        String truncated = DiffRenderer.render(java, 200);
        assertThat(truncated).contains("diff truncated");
        assertThat(truncated.length()).isLessThan(300);
    }
}
