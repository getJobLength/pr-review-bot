package dev.reviewbot.bitbucket;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Bitbucket Cloud connection and webhook settings ({@code reviewbot.bitbucket.*}). */
@ConfigurationProperties("reviewbot.bitbucket")
public record BitbucketProperties(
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

    public boolean hasCredentials() {
        return hasText(accessToken) || hasText(apiToken);
    }

    @Override
    public String toString() {
        return "BitbucketProperties[baseUrl=" + baseUrl + ", auth="
                + (hasText(accessToken) ? "bearer" : hasText(apiToken) ? "basic" : "none") + "]";
    }

    private static boolean hasText(String s) {
        return s != null && !s.isBlank();
    }
}
