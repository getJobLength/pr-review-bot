package dev.reviewbot.config;

import dev.reviewbot.review.Severity;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * All configuration of the bot, bound from {@code reviewbot.*} in application.yml.
 * Secrets are expected to come in through {@code ${ENV_VAR}} placeholders.
 */
@ConfigurationProperties("reviewbot")
public record ReviewBotProperties(
        @DefaultValue Bitbucket bitbucket,
        Map<String, Provider> providers,
        @DefaultValue Review review,
        @DefaultValue Summary summary,
        @DefaultValue Context context,
        @DefaultValue Retry retry) {

    public ReviewBotProperties {
        providers = providers == null ? Map.of() : Map.copyOf(providers);
    }

    /** Bitbucket Cloud connection and webhook settings. */
    public record Bitbucket(
            @DefaultValue("https://api.bitbucket.org/2.0") String baseUrl,
            /* Repository/project/workspace access token (sent as Bearer). Takes precedence over username + apiToken. */
            String accessToken,
            /* Atlassian account email or Bitbucket username, used with apiToken for HTTP Basic auth. */
            String username,
            String apiToken,
            /* Secret configured on the Bitbucket webhook; used to verify X-Hub-Signature. */
            String webhookSecret,
            /* Only for local experiments: accept webhooks when no secret is configured. */
            @DefaultValue("false") boolean allowUnsignedWebhooks,
            @DefaultValue("30s") Duration timeout) {

        @Override
        public String toString() {
            return "Bitbucket[baseUrl=" + baseUrl + ", auth=" + (hasText(accessToken) ? "bearer" : hasText(apiToken) ? "basic" : "none") + "]";
        }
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
            @DefaultValue("180s") Duration timeout) {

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
            @DefaultValue("minor") Severity minSeverity,
            @DefaultValue("25") int maxComments,
            /* Budget for the rendered diff of one batch (tokens, estimated as chars / 4). */
            @DefaultValue("24000") int maxDiffTokensPerBatch,
            /* Model comments on lines outside the diff are moved to the nearest changed line within this distance, else dropped. */
            @DefaultValue("5") int lineSnapDistance,
            @DefaultValue({"**/package-lock.json", "**/yarn.lock", "**/pnpm-lock.yaml", "**/*.lock", "**/go.sum",
                    "**/*.min.js", "**/*.min.css", "**/*.map", "**/dist/**", "**/build/**", "**/target/**",
                    "**/generated/**", "**/*.generated.*", "**/*.pb.go", "**/*.svg", "**/*.png", "**/*.jpg",
                    "**/*.jpeg", "**/*.gif", "**/*.ico", "**/*.pdf", "**/*.jar", "**/*.zip"}) List<String> ignore,
            @DefaultValue("@reviewbot review") String triggerPhrase,
            @DefaultValue("true") boolean postInline,
            @DefaultValue("true") boolean skipDrafts,
            /* html-comment (<!-- ... -->) or link-reference ([//]: # (...)) for the hidden markers in bot comments. */
            @DefaultValue("html-comment") String markerStyle) {}

    /** How the PR summary comment is produced. */
    public record Summary(
            /* single | fallback (ensemble is treated as fallback for summaries) */
            @DefaultValue("single") String strategy,
            @DefaultValue("claude-haiku") List<String> providers,
            @DefaultValue("48000") int maxDiffTokens,
            @DefaultValue("true") boolean enabled) {}

    /** Codebase-aware context sent along with the diff. */
    public record Context(
            @DefaultValue("true") boolean fullFiles,
            @DefaultValue("6000") int maxFileTokens,
            @DefaultValue("24000") int maxContextTokens,
            @DefaultValue("true") boolean codeSearch,
            @DefaultValue("8") int maxSearchSymbols,
            @DefaultValue("3") int maxSearchResultsPerSymbol,
            @DefaultValue({".reviewbot.yml", "REVIEWBOT.md"}) List<String> guidelineFiles) {}

    /** Retry policy for LLM calls (429 / 5xx / network errors). */
    public record Retry(
            @DefaultValue("4") int maxAttempts,
            @DefaultValue("2s") Duration initialBackoff,
            @DefaultValue("30s") Duration maxBackoff) {}

    static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
