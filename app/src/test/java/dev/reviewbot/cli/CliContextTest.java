package dev.reviewbot.cli;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

/** The CLI profile wires up without a web server; without --workspace/--repo/--pr it prints usage. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, args = "review")
@ActiveProfiles("cli")
class CliContextTest {

    @Autowired
    CliRunner runner;

    @Test
    void cliRunnerIsWiredAndReportsUsageError() {
        assertThat(runner.getExitCode()).isEqualTo(2);
    }
}
