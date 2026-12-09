package dev.reviewbot.github;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Low-level HTTP access to the GitHub REST API (github.com or GitHub Enterprise Server). Redirects are followed by hand
 * so the token is only ever sent to the API host.
 */
public class GitHubApi {

    public static final String JSON = "application/vnd.github+json";
    private static final String API_VERSION = "2022-11-28";
    private static final int MAX_REDIRECTS = 5;

    private final RestClient rest;
    private final String apiUrl;
    private final String apiHost;

    public GitHubApi(RestClient.Builder builder, GitHubProperties properties) {
        this(builder, properties, true);
    }

    /** For tests: the builder is used as-is (for example bound to {@code MockRestServiceServer}). */
    public static GitHubApi forTesting(RestClient.Builder builder, GitHubProperties properties) {
        return new GitHubApi(builder, properties, false);
    }

    private GitHubApi(RestClient.Builder builder, GitHubProperties properties, boolean useJdkClient) {
        String url = properties.apiUrl();
        this.apiUrl = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        this.apiHost = URI.create(apiUrl).getHost();
        if (useJdkClient) {
            HttpClient http = HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(properties.timeout())
                    .build();
            JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
            factory.setReadTimeout(properties.timeout());
            builder = builder.requestFactory(factory);
        }
        this.rest = builder.build();
    }

    public record Response(int status, HttpHeaders headers, String body) {

        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    public UriComponentsBuilder uri() {
        return UriComponentsBuilder.fromUriString(apiUrl);
    }

    /** GraphQL endpoint: {@code https://api.github.com/graphql}, or {@code https://HOST/api/graphql} on Enterprise Server. */
    public URI graphqlUri() {
        String base = apiUrl.endsWith("/api/v3") ? apiUrl.substring(0, apiUrl.length() - 2) : apiUrl + "/";
        return URI.create(base + "graphql");
    }

    /** Sends a request; never throws on HTTP error status (see {@link #check}). */
    public Response send(HttpMethod method, URI uri, String authorization, String accept, Object jsonBody) {
        URI current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URI target = current;
            boolean sameHost = apiHost != null && apiHost.equalsIgnoreCase(target.getHost());
            Response response;
            try {
                RestClient.RequestBodySpec spec = rest.method(method).uri(target).headers(h -> {
                    h.set(HttpHeaders.ACCEPT, accept == null ? JSON : accept);
                    h.set("X-GitHub-Api-Version", API_VERSION);
                    h.set(HttpHeaders.USER_AGENT, "pr-review-bot");
                    if (authorization != null && sameHost) {
                        h.set(HttpHeaders.AUTHORIZATION, authorization);
                    }
                });
                if (jsonBody != null) {
                    spec.contentType(MediaType.APPLICATION_JSON).body(jsonBody);
                }
                response = spec.exchange((req, res) -> read(res));
            } catch (ResourceAccessException e) {
                throw new GitHubException("GitHub request failed: " + e.getMessage(), e);
            }
            boolean redirect = response.status() >= 300 && response.status() < 400 && response.headers().getLocation() != null;
            if (!redirect || method != HttpMethod.GET) {
                return response;
            }
            current = target.resolve(response.headers().getLocation());
        }
        throw new GitHubException(310, "Too many redirects for " + uri.getPath());
    }

    private static Response read(ClientHttpResponse res) throws IOException {
        return new Response(res.getStatusCode().value(), res.getHeaders(),
                new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    /** Throws {@link GitHubException} unless the response is 2xx. */
    public static Response check(Response response, String what) {
        if (!response.ok()) {
            String body = response.body().length() > 500 ? response.body().substring(0, 500) + "..." : response.body();
            throw new GitHubException(response.status(), "GitHub " + response.status() + " for " + what + ": " + body);
        }
        return response;
    }

    /** The {@code rel="next"} URL from a {@code Link} header, or null. */
    public static URI nextLink(HttpHeaders headers) {
        String link = headers.getFirst(HttpHeaders.LINK);
        if (link == null) {
            return null;
        }
        for (String part : link.split(",")) {
            String[] pieces = part.split(";");
            if (pieces.length >= 2 && pieces[1].replace(" ", "").equals("rel=\"next\"")) {
                String url = pieces[0].strip();
                if (url.startsWith("<") && url.endsWith(">")) {
                    return URI.create(url.substring(1, url.length() - 1));
                }
            }
        }
        return null;
    }
}
