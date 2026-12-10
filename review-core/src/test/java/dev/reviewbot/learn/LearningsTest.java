package dev.reviewbot.learn;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.host.FakeHost;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.review.BotCommand;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LearningsTest {

    private static final PrRef REF = new PrRef("acme", "shop", 7);

    @Test
    void markdownRoundTripsAndToleratesHandEdits() {
        List<Learning> list = List.of(
                new Learning("L1a2b3c", "Prefer constructor injection.", "src/**", "alice", "PR #12"),
                new Learning("L4d5e6f", "Tests may use field injection.", null, "", ""));
        String md = "Some header people can edit.\n\n" + LearningsMarkdown.render(list) + "\nA trailing note.\n";

        assertThat(LearningsMarkdown.parse(md)).isEqualTo(list);
        assertThat(LearningsMarkdown.render(list)).contains(
                "- `L1a2b3c` Prefer constructor injection. _(path: `src/**`; @alice, PR #12)_",
                "- `L4d5e6f` Tests may use field injection.\n");
        // A line someone added by hand, without metadata, is a learning too.
        assertThat(LearningsMarkdown.parse("* `L999999` No wildcard imports."))
                .singleElement().satisfies(l -> assertThat(l.text()).isEqualTo("No wildcard imports."));
        // So is a plain bullet without an id; it gets a stable id so it can be forgotten.
        List<Learning> plain = LearningsMarkdown.parse("Intro text.\n\n- Use AssertJ, not Hamcrest. _(path: `**/test/**`)_\n");
        assertThat(plain).singleElement().satisfies(l -> {
            assertThat(l.id()).matches("L[0-9a-f]{6}");
            assertThat(l.text()).isEqualTo("Use AssertJ, not Hamcrest.");
            assertThat(l.path()).isEqualTo("**/test/**");
        });
        assertThat(LearningsMarkdown.parse("- Use AssertJ, not Hamcrest.").getFirst().id()).isEqualTo(plain.getFirst().id());
    }

    @Test
    void learningTextIsOneLineAndBounded() {
        Learning l = new Learning("L1", "first line\n  second line " + "x".repeat(600), " ", null, null);
        assertThat(l.text()).doesNotContain("\n").startsWith("first line second line").hasSize(Learning.MAX_TEXT);
        assertThat(l.path()).isNull();
    }

    @Test
    void fileStoreKeepsOneFilePerRepository(@TempDir Path dir) throws Exception {
        FileLearningStore store = new FileLearningStore(dir, new ObjectMapper());
        FakeHost host = new FakeHost(null);
        Learning a = store.add(host, REF, new Learning(null, "Rule A", null, "alice", "PR #7"));
        store.add(host, new PrRef("acme", "other", 1), new Learning(null, "Rule B", null, "bob", "PR #1"));

        assertThat(a.id()).matches("L[0-9a-f]{6}");
        assertThat(store.list(host, REF)).containsExactly(a);
        assertThat(Files.exists(dir.resolve("fake/acme/shop.json"))).isTrue();
        assertThat(store.remove(host, REF, a.id().toUpperCase())).isTrue();
        assertThat(store.remove(host, REF, a.id())).isFalse();
        assertThat(store.list(host, REF)).isEmpty();
        assertThat(store.list(host, new PrRef("acme", "other", 1))).hasSize(1);
    }

    @Test
    void commandsAreParsedWithTheirArguments() {
        assertThat(BotCommand.parse("@reviewbot learn: We use Lombok's @Value for DTOs, so don't flag missing getters.",
                "@reviewbot", null)).isEqualTo(BotCommand.LEARN);
        assertThat(BotCommand.argument("@reviewbot learn: We use Lombok's @Value for DTOs.", "@reviewbot", "learn"))
                .isEqualTo("We use Lombok's @Value for DTOs.");
        assertThat(BotCommand.parse("@reviewbot learnings", "@reviewbot", null)).isEqualTo(BotCommand.LEARNINGS);
        assertThat(BotCommand.parse("@reviewbot forget L1a2b3c", "@reviewbot", null)).isEqualTo(BotCommand.FORGET);
        assertThat(BotCommand.argument("@reviewbot forget L1a2b3c", "@reviewbot", "forget")).isEqualTo("L1a2b3c");
        assertThat(BotCommand.parse("@reviewbot forget about the old API, is this right?", "@reviewbot", null))
                .isEqualTo(BotCommand.CHAT);
        assertThat(BotCommand.parse("> @reviewbot learn: quoted", "@reviewbot", null)).isEqualTo(BotCommand.NONE);
    }
}
