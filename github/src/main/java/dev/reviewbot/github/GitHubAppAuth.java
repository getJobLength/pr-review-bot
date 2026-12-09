package dev.reviewbot.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpMethod;

/**
 * Authentication for GitHub API calls.
 *
 * <p>As a GitHub App: sign a JWT with the app's private key, find the installation for the repository
 * ({@code GET /repos/{owner}/{repo}/installation}, or from the webhook payload), and exchange the JWT for an
 * installation access token ({@code POST /app/installations/{id}/access_tokens}). Tokens are cached until five
 * minutes before they expire. With {@code reviewbot.github.token} set, that token is used for everything instead.
 */
public class GitHubAppAuth {

    private static final Duration REFRESH_MARGIN = Duration.ofMinutes(5);

    private final GitHubApi api;
    private final GitHubProperties properties;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Map<String, Long> installationByRepo = new ConcurrentHashMap<>();
    private final Map<Long, CachedToken> tokens = new ConcurrentHashMap<>();
    private volatile PrivateKey privateKey;

    public GitHubAppAuth(GitHubApi api, GitHubProperties properties, ObjectMapper mapper, Clock clock) {
        this.api = api;
        this.properties = properties;
        this.mapper = mapper;
        this.clock = clock;
    }

    private record CachedToken(String token, Instant expiresAt) {}

    /** Value for the Authorization header of a call about {@code owner/repo}. */
    public String authorization(String owner, String repo) {
        if (GitHubProperties.hasText(properties.token())) {
            return "Bearer " + properties.token().strip();
        }
        return "Bearer " + installationToken(installationId(owner, repo));
    }

    /** Webhook payloads carry the installation id; remembering it saves a lookup. */
    public void rememberInstallation(String owner, String repo, long installationId) {
        installationByRepo.put(key(owner, repo), installationId);
    }

    long installationId(String owner, String repo) {
        Long cached = installationByRepo.get(key(owner, repo));
        if (cached != null) {
            return cached;
        }
        var uri = api.uri().pathSegment("repos", owner, repo, "installation").build().toUri();
        JsonNode json = readJson(GitHubApi.check(api.send(HttpMethod.GET, uri, "Bearer " + jwt(), null, null),
                "installation lookup for " + owner + "/" + repo + " (is the app installed on this repository?)"));
        long id = json.path("id").asLong(-1);
        if (id < 0) {
            throw new GitHubException(0, "No installation id for " + owner + "/" + repo);
        }
        installationByRepo.put(key(owner, repo), id);
        return id;
    }

    String installationToken(long installationId) {
        Instant now = clock.instant();
        CachedToken cached = tokens.get(installationId);
        if (cached != null && now.isBefore(cached.expiresAt().minus(REFRESH_MARGIN))) {
            return cached.token();
        }
        synchronized (this) {
            cached = tokens.get(installationId);
            if (cached != null && now.isBefore(cached.expiresAt().minus(REFRESH_MARGIN))) {
                return cached.token();
            }
            var uri = api.uri().pathSegment("app", "installations", String.valueOf(installationId), "access_tokens")
                    .build().toUri();
            JsonNode json = readJson(GitHubApi.check(api.send(HttpMethod.POST, uri, "Bearer " + jwt(), null, Map.of()),
                    "installation token for installation " + installationId));
            String token = json.path("token").asText(null);
            if (token == null) {
                throw new GitHubException(0, "GitHub returned no installation token");
            }
            Instant expires = json.hasNonNull("expires_at") ? Instant.parse(json.path("expires_at").asText())
                    : now.plus(Duration.ofHours(1));
            tokens.put(installationId, new CachedToken(token, expires));
            return token;
        }
    }

    String jwt() {
        if (!properties.hasAppCredentials()) {
            throw new IllegalStateException("GitHub is not configured: set reviewbot.github.app-id and "
                    + "private-key/private-key-path (or reviewbot.github.token)");
        }
        return AppJwt.create(properties.appId().strip(), privateKey(), clock.instant());
    }

    private PrivateKey privateKey() {
        PrivateKey key = privateKey;
        if (key == null) {
            String pem = properties.privateKey();
            if (!GitHubProperties.hasText(pem)) {
                try {
                    pem = Files.readString(Path.of(properties.privateKeyPath()));
                } catch (IOException e) {
                    throw new UncheckedIOException("Cannot read reviewbot.github.private-key-path", e);
                }
            }
            key = AppJwt.parsePrivateKey(pem);
            privateKey = key;
        }
        return key;
    }

    private JsonNode readJson(GitHubApi.Response response) {
        try {
            return mapper.readTree(response.body());
        } catch (IOException e) {
            throw new GitHubException("Invalid JSON from GitHub", e);
        }
    }

    private static String key(String owner, String repo) {
        return (owner + "/" + repo).toLowerCase(java.util.Locale.ROOT);
    }
}
