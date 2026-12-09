package dev.reviewbot.review;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class BotCommandTest {

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', value = {
            "@reviewbot review                         | REVIEW",
            "Please @ReviewBot review again             | REVIEW",
            "@reviewbot full review                     | FULL_REVIEW",
            "@reviewbot pause                           | PAUSE",
            "@reviewbot: resume!                        | RESUME",
            "@reviewbot summary                         | SUMMARY",
            "@reviewbot resolve                         | RESOLVE",
            "@reviewbot help                            | HELP",
            "@reviewbot                                 | HELP",
            "@reviewbot why is line 13 a security bug?  | CHAT",
            "@reviewbot review this loop and tell me whether the lock is needed | CHAT",
            "Looks good to me                           | NONE",
            "ping @reviewbotter please                  | NONE",
            "> @reviewbot pause                         | NONE",
            "Run `@reviewbot pause` to stop             | NONE",
            "<!-- reviewbot:reply --> @reviewbot pause  | NONE"})
    void parsesCommands(String body, BotCommand expected) {
        assertThat(BotCommand.parse(body, "@reviewbot", "@reviewbot review")).isEqualTo(expected);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"/ai-review please | REVIEW", "nothing here | NONE"})
    void legacyTriggerPhraseStillRequestsAReview(String body, BotCommand expected) {
        assertThat(BotCommand.parse(body, "@reviewbot", "/ai-review")).isEqualTo(expected);
    }

    @Test
    void multiLineMessagesAreQuestions() {
        assertThat(BotCommand.parse("@reviewbot pause\nand also explain line 4", "@reviewbot", null)).isEqualTo(BotCommand.CHAT);
        assertThat(BotCommand.mentions("hey @ReviewBot", "@reviewbot")).isTrue();
    }
}
