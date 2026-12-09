package dev.reviewbot.cli;

import dev.reviewbot.host.HostRegistry;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.review.CommentFormatter;
import dev.reviewbot.review.Finding;
import dev.reviewbot.review.ReviewEngine;
import dev.reviewbot.review.ReviewOutcome;
import java.io.PrintStream;
import java.util.HashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * {@code java -jar pr-review-bot.jar review [--platform bitbucket|github] --owner O --repo R --pr N [--dry-run] [--force]}
 *
 * <p>With {@code --dry-run} the review is printed instead of posted. Without it, comments are posted exactly as the
 * webhook flow would. {@code --force} reviews even if the current commit was already reviewed (always on for dry runs).
 */
@Component
@Profile("cli")
public class CliRunner implements CommandLineRunner, ExitCodeGenerator {

    private final ReviewEngine engine;
    private final HostRegistry hosts;
    private final CommentFormatter formatter;
    private final PrintStream out;
    private int exitCode;

    @Autowired
    public CliRunner(ReviewEngine engine, HostRegistry hosts, CommentFormatter formatter) {
        this(engine, hosts, formatter, System.out);
    }

    CliRunner(ReviewEngine engine, HostRegistry hosts, CommentFormatter formatter, PrintStream out) {
        this.engine = engine;
        this.hosts = hosts;
        this.formatter = formatter;
        this.out = out;
    }

    @Override
    public void run(String... args) {
        if (args.length > 0 && GitHubEventCommand.COMMAND.equals(args[0])) {
            return;
        }
        Map<String, String> opts = parse(args);
        String platform = opts.getOrDefault("platform", "bitbucket");
        String owner = opts.getOrDefault("owner", opts.get("workspace"));
        String repo = opts.get("repo");
        String pr = opts.get("pr");
        if (owner == null || repo == null || pr == null) {
            out.println("Usage: review [--platform bitbucket|github] --owner <workspace-or-owner> --repo <repo> --pr <number>"
                    + " [--dry-run] [--force]\n       (--workspace is an alias of --owner)");
            exitCode = 2;
            return;
        }
        boolean dryRun = opts.containsKey("dry-run");
        boolean force = dryRun || opts.containsKey("force");
        try {
            ReviewOutcome outcome = engine.run(hosts.get(platform), new PrRef(owner, repo, Long.parseLong(pr)),
                    new ReviewEngine.Options(force, dryRun));
            print(outcome, dryRun);
        } catch (RuntimeException e) {
            out.println("Review failed: " + e.getMessage());
            exitCode = 1;
        }
    }

    private void print(ReviewOutcome outcome, boolean dryRun) {
        if (outcome.isSkipped()) {
            out.println("Skipped: " + outcome.skippedReason() + " (use --force to review anyway)");
            return;
        }
        out.println(dryRun ? "=== DRY RUN: nothing was posted ===" : "=== Review posted ===");
        out.println();
        out.println("----- Summary comment -----");
        out.println(formatter.summary(outcome));
        out.println();
        out.println("----- Inline comments (" + outcome.findings().size() + ") -----");
        for (Finding f : outcome.findings()) {
            out.println();
            out.println(">>> " + f.path() + ":" + f.line());
            out.println(formatter.inline(f));
        }
    }

    static Map<String, String> parse(String[] args) {
        Map<String, String> result = new HashMap<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) {
                continue;
            }
            String key = a.substring(2);
            int eq = key.indexOf('=');
            if (eq >= 0) {
                result.put(key.substring(0, eq), key.substring(eq + 1));
            } else if (i + 1 < args.length && !args[i + 1].startsWith("--")) {
                result.put(key, args[++i]);
            } else {
                result.put(key, "true");
            }
        }
        return result;
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }
}
