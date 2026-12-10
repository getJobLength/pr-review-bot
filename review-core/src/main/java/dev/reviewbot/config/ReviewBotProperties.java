package dev.reviewbot.config;

import dev.reviewbot.review.Severity;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Platform-neutral configuration, bound from {@code reviewbot.*} in application.yml (the Bitbucket and GitHub
 * modules bind {@code reviewbot.bitbucket.*} and {@code reviewbot.github.*} themselves). Secrets are expected to come
 * in through {@code ${ENV_VAR}} placeholders.
 */
@ConfigurationProperties("reviewbot")
public record ReviewBotProperties(
        Map<String, Provider> providers,
        @DefaultValue Review review,
        @DefaultValue Summary summary,
        @DefaultValue Context context,
        @DefaultValue Chat chat,
        @DefaultValue Learnings learnings,
        @DefaultValue Cost cost,
        @DefaultValue Retry retry,
        @DefaultValue Analysis analysis) {

    public ReviewBotProperties {
        providers = providers == null ? Map.of() : Map.copyOf(providers);
    }

    /**
     * One named LLM endpoint. {@code type} is {@code anthropic}, {@code openai} or {@code openai-compatible}.
     */
    public record Provider(
            String type,
            String model,
            String apiKey,
            /* Optional for anthropic/openai, required for openai-compatible. */
            String baseUrl,
            @DefaultValue("8192") int maxTokens,
            Double temperature,
            /* openai / openai-compatible only: json_schema (structured outputs), json_object, or prompt (schema in the prompt). */
            @DefaultValue("json_schema") String responseFormat,
            /* openai / openai-compatible only: request strict schema adherence. */
            @DefaultValue("true") boolean strict,
            @DefaultValue("180s") Duration timeout,
            /* Most calls to this provider at once (others wait); 0 means no limit. */
            @DefaultValue("0") int maxConcurrent) {

        @Override
        public String toString() {
            return "Provider[type=" + type + ", model=" + model + ", baseUrl=" + baseUrl + "]";
        }
    }

    /** How findings (inline comments) are produced and filtered. */
    public record Review(
            /* single | fallback | ensemble */
            @DefaultValue("single") String strategy,
            /* single: first entry; fallback: tried in order; ensemble: all run in parallel. */
            @DefaultValue("claude-opus") List<String> providers,
            /* Optional provider that consolidates ensemble findings. */
            String judge,
            /* Findings below this severity are dropped. */
            @DefaultValue("nit") Severity minSeverity,
            /* Findings at or above this severity become inline comments; the rest are listed as nitpicks in the summary. */
            @DefaultValue("minor") Severity inlineMinSeverity,
            /* Maximum number of inline comments per review. */
            @DefaultValue("25") int maxComments,
            @DefaultValue("30") int maxNitpicks,
            /* chill: only clear problems; assertive: also smaller issues and style. Repositories can override it. */
            @DefaultValue("chill") String profile,
            /* Budget for the rendered diff of one batch (tokens, estimated as chars / 4). */
            @DefaultValue("24000") int maxDiffTokensPerBatch,
            /* Model comments on lines outside the diff are moved to the nearest changed line within this distance, else dropped. */
            @DefaultValue("5") int lineSnapDistance,
            @DefaultValue({"**/package-lock.json", "**/yarn.lock", "**/pnpm-lock.yaml", "**/*.lock", "**/go.sum",
                    "**/*.min.js", "**/*.min.css", "**/*.map", "**/dist/**", "**/build/**", "**/target/**",
                    "**/generated/**", "**/*.generated.*", "**/*.pb.go", "**/*.svg", "**/*.png", "**/*.jpg",
                    "**/*.jpeg", "**/*.gif", "**/*.ico", "**/*.pdf", "**/*.jar", "**/*.zip"}) List<String> ignore,
            /* How people address the bot in comments, for example "@reviewbot pause" or "@reviewbot why is this a bug?". */
            @DefaultValue("@reviewbot") String mention,
            /* Kept for compatibility: a comment containing this phrase requests a review. */
            @DefaultValue("@reviewbot review") String triggerPhrase,
            /* Review only the commits pushed since the last review (when the host can produce that diff). */
            @DefaultValue("true") boolean incremental,
            @DefaultValue("true") boolean postInline,
            @DefaultValue("true") boolean skipDrafts,
            /* html-comment (<!-- ... -->) or link-reference ([//]: # (...)) for the hidden markers in bot comments. */
            @DefaultValue("html-comment") String markerStyle,
            /* On incremental reviews, ask a model whether the bot's open comments on changed files are fixed, and resolve them. */
            @DefaultValue("true") boolean autoResolve,
            /* Providers for that check, tried in order; empty means the summary providers (usually a cheap model). */
            List<String> resolveProviders) {

        public Review {
            resolveProviders = resolveProviders == null ? List.of() : List.copyOf(resolveProviders);
        }
    }

    /** How the PR summary comment is produced. */
    public record Summary(
            /* single | fallback (ensemble is treated as fallback for summaries) */
            @DefaultValue("single") String strategy,
            @DefaultValue("claude-haiku") List<String> providers,
            @DefaultValue("48000") int maxDiffTokens,
            @DefaultValue("true") boolean enabled,
            /* Write a high-level summary into the PR description (between hidden markers, or at an "@reviewbot summary" placeholder). */
            @DefaultValue("true") boolean updateDescription,
            /* Ask for a Mermaid sequence diagram where the change has an interesting flow (rendered on GitHub). */
            @DefaultValue("true") boolean sequenceDiagrams) {}

    /** Answers to questions in comment threads and @mentions. */
    public record Chat(
            @DefaultValue("true") boolean enabled,
            /* Providers tried in order; empty means the review providers. */
            List<String> providers,
            @DefaultValue("24000") int maxContextTokens) {

        public Chat {
            providers = providers == null ? List.of() : List.copyOf(providers);
        }
    }

    /**
     * Team preferences learned from review discussions ({@code @reviewbot learn: ...}, or a reply that rejects a
     * comment as against the team's conventions), added to later review prompts for the same repository.
     *
     * @param store       {@code file} (JSON files under {@code dir}), {@code host} (a note on the code host, on
     *                    GitHub an issue labelled "reviewbot"; for GitHub Actions) or {@code none}
     * @param maxInPrompt most recent learnings added to a prompt
     * @param fromReplies extract learnings from replies that disagree with a bot comment
     */
    public record Learnings(
            @DefaultValue("file") String store,
            @DefaultValue("data/learnings") String dir,
            @DefaultValue("40") int maxInPrompt,
            @DefaultValue("true") boolean fromReplies) {}

    /** Codebase-aware context sent along with the diff. */
    public record Context(
            @DefaultValue("true") boolean fullFiles,
            @DefaultValue("6000") int maxFileTokens,
            @DefaultValue("24000") int maxContextTokens,
            @DefaultValue("true") boolean codeSearch,
            @DefaultValue("8") int maxSearchSymbols,
            @DefaultValue("3") int maxSearchResultsPerSymbol,
            @DefaultValue({".reviewbot.yml", "REVIEWBOT.md"}) List<String> guidelineFiles) {}

    /**
     * Cost tracking and control.
     *
     * @param prices            USD per million tokens, keyed by model id (as sent to the API)
     * @param maxPerReview      optional budget for one review run in USD; when the estimate is higher the review is
     *                          routed to the small-change providers, and skipped if even those exceed it
     * @param routing           which providers review which pull requests
     */
    public record Cost(
            Map<String, Price> prices,
            Double maxPerReview,
            @DefaultValue Routing routing) {

        public Cost {
            prices = prices == null ? Map.of() : Map.copyOf(prices);
        }

        /** Price of a model, also matching ids with a suffix (for example a dated snapshot). */
        public java.util.Optional<Price> priceOf(String model) {
            if (model == null) {
                return java.util.Optional.empty();
            }
            Price exact = prices.get(model);
            if (exact != null) {
                return java.util.Optional.of(exact);
            }
            return prices.entrySet().stream().filter(e -> model.startsWith(e.getKey()))
                    .max(java.util.Comparator.comparingInt(e -> e.getKey().length())).map(Map.Entry::getValue);
        }
    }

    /**
     * USD per million input and output tokens. Some models charge more for long prompts: when a call's input exceeds
     * {@code longContextAbove} tokens, {@code longInput} and {@code longOutput} apply to the whole call.
     */
    public record Price(double input, double output, Long longContextAbove, Double longInput, Double longOutput) {

        /** Price multipliers for prompt caching (Anthropic, 5-minute cache): writes 1.25x, reads 0.1x the input price. */
        public static final double CACHE_WRITE_FACTOR = 1.25;
        public static final double CACHE_READ_FACTOR = 0.1;

        /** USD for one call. */
        public double cost(long inputTokens, long outputTokens) {
            return cost(inputTokens, outputTokens, 0, 0);
        }

        /** USD for one call; {@code inputTokens} includes the cache writes and reads. */
        public double cost(long inputTokens, long outputTokens, long cacheWriteTokens, long cacheReadTokens) {
            boolean longContext = longContextAbove != null && inputTokens > longContextAbove;
            double in = longContext && longInput != null ? longInput : input;
            double out = longContext && longOutput != null ? longOutput : output;
            long uncached = Math.max(0, inputTokens - cacheWriteTokens - cacheReadTokens);
            double inputCost = uncached * in + cacheWriteTokens * in * CACHE_WRITE_FACTOR + cacheReadTokens * in * CACHE_READ_FACTOR;
            return (inputCost + outputTokens * out) / 1_000_000d;
        }
    }

    /**
     * Model routing by pull request size and risk. Disabled by default: then {@code review.providers} review everything.
     *
     * @param smallMaxLines  changed lines (added + removed, reviewable files) up to which a change counts as small
     * @param smallProviders providers for small changes
     * @param largeMinLines  changed lines from which a change counts as large
     * @param largeProviders providers for large or risky changes
     * @param riskyPaths     globs; touching any of these makes a change risky regardless of size
     */
    public record Routing(
            @DefaultValue("false") boolean enabled,
            @DefaultValue("150") int smallMaxLines,
            List<String> smallProviders,
            @DefaultValue("800") int largeMinLines,
            List<String> largeProviders,
            List<String> riskyPaths) {

        public Routing {
            smallProviders = smallProviders == null ? List.of() : List.copyOf(smallProviders);
            largeProviders = largeProviders == null ? List.of() : List.copyOf(largeProviders);
            riskyPaths = riskyPaths == null ? List.of() : List.copyOf(riskyPaths);
        }
    }

    /**
     * Static analysis results (Checkstyle, PMD, SpotBugs, any SARIF) read from report files after a build, for
     * example in GitHub Actions. Results on changed lines are given to the model as context and, unless the model
     * already reported them, posted as findings attributed to the tool.
     *
     * @param reports     report globs relative to {@code root}, for example {@code **}{@code /target/pmd.xml}
     * @param root        workspace root; empty means {@code GITHUB_WORKSPACE}, else the working directory
     * @param minSeverity results below this are not posted (they still reach the model)
     * @param maxFindings most results posted per review
     */
    public record Analysis(
            @DefaultValue("true") boolean enabled,
            List<String> reports,
            @DefaultValue("") String root,
            @DefaultValue("minor") String minSeverity,
            @DefaultValue("20") int maxFindings) {

        public Analysis {
            reports = reports == null ? List.of() : List.copyOf(reports);
        }
    }

    /** Retry policy for LLM calls (429 / 5xx / network errors). */
    public record Retry(
            @DefaultValue("4") int maxAttempts,
            @DefaultValue("2s") Duration initialBackoff,
            @DefaultValue("30s") Duration maxBackoff) {}
}
