package dev.reviewbot.github;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * GitHub settings ({@code reviewbot.github.*}). Normally the bot authenticates as a GitHub App ({@code appId} +
 * private key); {@code token} (a personal access token or fine-grained token) is an alternative for local CLI runs.
 */
@ConfigurationProperties("reviewbot.github")
public record GitHubProperties(
        /* https://api.github.com, or https://HOST/api/v3 for GitHub Enterprise Server. */
        @DefaultValue("https://api.github.com") String apiUrl,
        /* GitHub App ID (or client ID); used as the JWT issuer. */
        String appId,
        /* App private key in PEM form (PKCS#1 "BEGIN RSA PRIVATE KEY" or PKCS#8). Literal "\n" sequences are accepted. */
        String privateKey,
        /* Alternative to privateKey: path to the downloaded .pem file. */
        String privateKeyPath,
        /* Alternative to App auth: a token used for every request (handy for CLI dry runs). */
        String token,
        /* Webhook secret configured on the GitHub App; used to verify X-Hub-Signature-256. */
        String webhookSecret,
        /* Only for local experiments: accept webhooks when no secret is configured. */
        @DefaultValue("false") boolean allowUnsignedWebhooks,
        /* Publish a check run with the review result (needs the checks:write permission). */
        @DefaultValue("true") boolean checkRun,
        @DefaultValue("AI review") String checkRunName,
        /* none: check is success/neutral; critical or major: check fails when findings of that severity or worse exist. */
        @DefaultValue("none") String checkRunFailOn,
        /* diff: GET the PR as application/vnd.github.diff (falls back to files); files: build the diff from /pulls/{n}/files. */
        @DefaultValue("diff") String diffSource,
        @DefaultValue("30s") Duration timeout) {

    public boolean hasAppCredentials() {
        return hasText(appId) && (hasText(privateKey) || hasText(privateKeyPath));
    }

    public boolean hasCredentials() {
        return hasText(token) || hasAppCredentials();
    }

    @Override
    public String toString() {
        return "GitHubProperties[apiUrl=" + apiUrl + ", auth="
                + (hasText(token) ? "token" : hasAppCredentials() ? "app " + appId : "none") + "]";
    }

    static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
