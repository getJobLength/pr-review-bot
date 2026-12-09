package dev.reviewbot;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Entry point. Without arguments it runs the webhook server (Bitbucket and GitHub); {@code review [--platform github] --owner O --repo R --pr N [--dry-run]}
 * runs a single review from the command line (see {@link dev.reviewbot.cli.CliRunner}); {@code github-event} handles one
 * GitHub Actions event (see {@link dev.reviewbot.cli.GitHubEventCommand}).
 */
@SpringBootApplication
public class ReviewBotApplication {

    public static void main(String[] args) {
        boolean cli = args.length > 0 && ("review".equals(args[0]) || "github-event".equals(args[0]));
        SpringApplicationBuilder app = new SpringApplicationBuilder(ReviewBotApplication.class);
        if (!cli) {
            app.run(args);
            return;
        }
        ConfigurableApplicationContext context = app.web(WebApplicationType.NONE).profiles("cli").run(args);
        System.exit(SpringApplication.exit(context));
    }
}
