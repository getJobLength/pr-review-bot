package dev.reviewbot.review;

import static org.assertj.core.api.Assertions.assertThat;

import dev.reviewbot.diff.DiffParser;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.host.HostComment;
import org.junit.jupiter.api.Test;

class AutoResolverTest {

    @Test
    void keepsTheCommentLineInsideAFileThatShrank() {
        FileDiff change = DiffParser.parse("""
                diff --git a/A.java b/A.java
                --- a/A.java
                +++ b/A.java
                @@ -1,1 +1,1 @@
                -x
                +a
                """).getFirst();
        HostComment comment = new HostComment(1, "Bug here", "A.java", 50, false);
        String prompt = AutoResolver.user(comment, "a\nb\nc\n", change);
        assertThat(prompt).contains("line 3", "lines 1-3", "1: a", "3: c");
    }
}
