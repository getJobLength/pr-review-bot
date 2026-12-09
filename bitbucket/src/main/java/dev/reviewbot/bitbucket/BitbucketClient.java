package dev.reviewbot.bitbucket;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.reviewbot.host.CodeSearchHit;
import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PullRequestInfo;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Minimal Bitbucket Cloud REST 2.0 client for what the review bot needs.
 *
 * <p>Authentication is either a Bearer access token (repository / project / workspace access token) or HTTP Basic
 * with a username/email and API token. Credentials are only sent to the configured API host (also when following
 * redirects).
 */
public class BitbucketClient {

    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_PAGES = 50;

    private final RestClient rest;
    private final String baseUrl;
    private final ObjectMapper mapper;

    /** Production constructor: JDK HttpClient that does not follow redirects on its own (they are followed here). */
    public BitbucketClient(RestClient.Builder builder, BitbucketProperties config, ObjectMapper mapper) {
        this(builder, config, mapper, true);
    }

    /** For tests: the builder is used as-is (for example bound to {@code MockRestServiceServer}). */
    public static BitbucketClient forTesting(RestClient.Builder builder, BitbucketProperties config, ObjectMapper mapper) {
        return new BitbucketClient(builder, config, mapper, false);
    }

    private BitbucketClient(RestClient.Builder builder, BitbucketProperties config, ObjectMapper mapper, boolean useJdkClient) {
        this.baseUrl = trimSlash(Objects.requireNonNull(config.baseUrl(), "reviewbot.bitbucket.base-url"));
        this.mapper = mapper;
        String authorization = authorization(config);
        String apiHost = URI.create(baseUrl).getHost();
        RestClient.Builder b = useJdkClient ? withJdkFactory(builder, config) : builder;
        this.rest = b
                .requestInterceptor((HttpRequest request, byte[] body, ClientHttpRequestExecution execution) -> {
                    if (authorization != null && apiHost != null && apiHost.equalsIgnoreCase(request.getURI().getHost())) {
                        request.getHeaders().set(HttpHeaders.AUTHORIZATION, authorization);
                    }
                    return execution.execute(request, body);
                })
                .build();
    }

    private static RestClient.Builder withJdkFactory(RestClient.Builder builder, BitbucketProperties config) {
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(config.timeout())
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(config.timeout());
        return builder.requestFactory(factory);
    }

    private static String authorization(BitbucketProperties config) {
        if (config.accessToken() != null && !config.accessToken().isBlank()) {
            return "Bearer " + config.accessToken().strip();
        }
        if (config.apiToken() != null && !config.apiToken().isBlank() && config.username() != null) {
            String raw = config.username().strip() + ":" + config.apiToken().strip();
            return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
        }
        return null;
    }

    // ---------------------------------------------------------------- pull requests

    public PullRequestInfo getPullRequest(String workspace, String repo, long prId) {
        JsonNode pr = getJson(prUri(workspace, repo, prId).build().toUri());
        return new PullRequestInfo(
                workspace,
                repo,
                pr.path("id").asLong(prId),
                pr.path("title").asText(""),
                pr.path("description").asText(pr.path("summary").path("raw").asText("")),
                pr.path("author").path("display_name").asText(pr.path("author").path("nickname").asText("")),
                pr.path("state").asText(""),
                pr.path("draft").asBoolean(false),
                pr.path("source").path("branch").path("name").asText(""),
                pr.path("source").path("commit").path("hash").asText(""),
                pr.path("destination").path("branch").path("name").asText(""),
                pr.path("destination").path("commit").path("hash").asText(""));
    }

    /** Unified diff of the PR. Bitbucket answers with a redirect to {@code /diff/{spec}}, which is followed. */
    public String getDiff(String workspace, String repo, long prId) {
        return getText(prUri(workspace, repo, prId).pathSegment("diff").build().toUri())
                .orElseThrow(() -> new BitbucketException(404, "Diff not found for " + workspace + "/" + repo + "#" + prId));
    }

    /** File content at a commit, or empty when the file does not exist (404). */
    public Optional<String> getFileContent(String workspace, String repo, String commit, String path) {
        UriComponentsBuilder b = repoUri(workspace, repo).pathSegment("src", commit);
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) {
                b.pathSegment(segment);
            }
        }
        return getText(b.build().toUri());
    }

    public List<HostComment> listComments(String workspace, String repo, long prId) {
        List<HostComment> result = new ArrayList<>();
        URI next = prUri(workspace, repo, prId).pathSegment("comments").queryParam("pagelen", 100).build().toUri();
        for (int page = 0; next != null && page < MAX_PAGES; page++) {
            JsonNode json = getJson(next);
            for (JsonNode c : json.path("values")) {
                JsonNode inline = c.path("inline");
                boolean hasInline = !inline.isMissingNode() && !inline.isNull();
                result.add(new HostComment(
                        c.path("id").asLong(),
                        c.path("content").path("raw").asText(""),
                        hasInline ? inline.path("path").asText(null) : null,
                        inline.path("to").isNumber() ? inline.path("to").asInt() : null,
                        c.path("deleted").asBoolean(false),
                        c.path("parent").path("id").isNumber() ? c.path("parent").path("id").asLong() : null,
                        c.path("user").path("display_name").asText(c.path("user").path("nickname").asText(""))));
            }
            String n = json.path("next").asText(null);
            next = n == null || n.isBlank() ? null : URI.create(n);
        }
        return result;
    }

    /** A reply in the thread of {@code parentId}. */
    public long createReply(String workspace, String repo, long prId, long parentId, String markdown) {
        ObjectNode body = mapper.createObjectNode();
        body.putObject("content").put("raw", markdown);
        body.putObject("parent").put("id", parentId);
        return postComment(workspace, repo, prId, body);
    }

    /** Diff between two commits ({@code /diff/{to}..{from}}: changes in {@code to} relative to {@code from}). */
    public Optional<String> getCommitRangeDiff(String workspace, String repo, String fromCommit, String toCommit) {
        return getText(repoUri(workspace, repo).pathSegment("diff", toCommit + ".." + fromCommit).build().toUri());
    }

    public void updateDescription(String workspace, String repo, long prId, String title, String description) {
        ObjectNode body = mapper.createObjectNode();
        body.put("title", title);
        body.put("description", description);
        URI uri = prUri(workspace, repo, prId).build().toUri();
        call(() -> rest.put().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body).retrieve()
                .onStatus(s -> s.isError(), (req, res) -> { throw error(req.getURI(), res); })
                .toBodilessEntity());
    }

    /** Marks a comment thread as resolved ({@code POST .../comments/{id}/resolve}). */
    public void resolveComment(String workspace, String repo, long prId, long commentId) {
        URI uri = prUri(workspace, repo, prId).pathSegment("comments", String.valueOf(commentId), "resolve").build().toUri();
        call(() -> rest.post().uri(uri).retrieve()
                .onStatus(s -> s.isError(), (req, res) -> { throw error(req.getURI(), res); })
                .toBodilessEntity());
    }

    public long createComment(String workspace, String repo, long prId, String markdown) {
        ObjectNode body = mapper.createObjectNode();
        body.putObject("content").put("raw", markdown);
        return postComment(workspace, repo, prId, body);
    }

    /**
     * Inline comment on a line of the new file. Only {@code to} is sent: sending both {@code from} and {@code to}
     * makes Bitbucket anchor the comment differently.
     */
    public long createInlineComment(String workspace, String repo, long prId, String path, int newLine, String markdown) {
        ObjectNode body = mapper.createObjectNode();
        body.putObject("content").put("raw", markdown);
        ObjectNode inline = body.putObject("inline");
        inline.put("path", path);
        inline.put("to", newLine);
        return postComment(workspace, repo, prId, body);
    }

    public void updateComment(String workspace, String repo, long prId, long commentId, String markdown) {
        ObjectNode body = mapper.createObjectNode();
        body.putObject("content").put("raw", markdown);
        URI uri = prUri(workspace, repo, prId).pathSegment("comments", String.valueOf(commentId)).build().toUri();
        call(() -> rest.put().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body).retrieve()
                .onStatus(s -> s.isError(), (req, res) -> { throw error(req.getURI(), res); })
                .toBodilessEntity());
    }

    private long postComment(String workspace, String repo, long prId, ObjectNode body) {
        URI uri = prUri(workspace, repo, prId).pathSegment("comments").build().toUri();
        JsonNode created = call(() -> rest.post().uri(uri).contentType(MediaType.APPLICATION_JSON).body(body).retrieve()
                .onStatus(s -> s.isError(), (req, res) -> { throw error(req.getURI(), res); })
                .body(JsonNode.class));
        return created == null ? -1 : created.path("id").asLong(-1);
    }

    // ---------------------------------------------------------------- code search

    /**
     * Bitbucket code search within one repository. Requires code search to be enabled for the workspace; callers
     * should treat failures as "no results".
     */
    public List<CodeSearchHit> searchCode(String workspace, String repo, String query, int limit) {
        URI uri = UriComponentsBuilder.fromUriString(baseUrl)
                .pathSegment("workspaces", workspace, "search", "code")
                .queryParam("search_query", "{q}")
                .queryParam("pagelen", Math.max(1, Math.min(limit, 100)))
                .encode()
                .buildAndExpand(query + " repo:" + repo)
                .toUri();
        JsonNode json = getJson(uri);
        List<CodeSearchHit> hits = new ArrayList<>();
        for (JsonNode v : json.path("values")) {
            String path = v.path("file").path("path").asText(null);
            if (path == null) {
                continue;
            }
            List<CodeSearchHit.MatchLine> lines = new ArrayList<>();
            for (JsonNode cm : v.path("content_matches")) {
                for (JsonNode l : cm.path("lines")) {
                    StringBuilder text = new StringBuilder();
                    for (JsonNode seg : l.path("segments")) {
                        text.append(seg.path("text").asText(""));
                    }
                    lines.add(new CodeSearchHit.MatchLine(l.path("line").asInt(), text.toString()));
                }
            }
            hits.add(new CodeSearchHit(path, lines));
            if (hits.size() >= limit) {
                break;
            }
        }
        return hits;
    }

    // ---------------------------------------------------------------- plumbing

    private UriComponentsBuilder repoUri(String workspace, String repo) {
        return UriComponentsBuilder.fromUriString(baseUrl).pathSegment("repositories", workspace, repo);
    }

    private UriComponentsBuilder prUri(String workspace, String repo, long prId) {
        return repoUri(workspace, repo).pathSegment("pullrequests", String.valueOf(prId));
    }

    private JsonNode getJson(URI uri) {
        String text = getText(uri).orElseThrow(() -> new BitbucketException(404, "Not found: " + uri.getPath()));
        try {
            return mapper.readTree(text);
        } catch (IOException e) {
            throw new BitbucketException("Invalid JSON from " + uri.getPath(), e);
        }
    }

    /** GET following up to {@value #MAX_REDIRECTS} redirects; empty on 404. */
    private Optional<String> getText(URI start) {
        URI current = start;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URI target = current;
            Fetch fetch = call(() -> rest.get().uri(target).accept(MediaType.ALL).exchange((req, res) -> read(target, res)));
            if (fetch.redirect() == null) {
                return Optional.ofNullable(fetch.body());
            }
            current = target.resolve(fetch.redirect());
        }
        throw new BitbucketException(310, "Too many redirects for " + start.getPath());
    }

    private Fetch read(URI uri, ClientHttpResponse res) throws IOException {
        int status = res.getStatusCode().value();
        if (res.getStatusCode().is3xxRedirection()) {
            URI location = res.getHeaders().getLocation();
            if (location == null) {
                throw new BitbucketException(status, "Redirect without Location from " + uri.getPath());
            }
            return new Fetch(null, location);
        }
        if (status == 404) {
            return new Fetch(null, null);
        }
        if (res.getStatusCode().isError()) {
            throw error(uri, res);
        }
        return new Fetch(new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8), null);
    }

    private static BitbucketException error(URI uri, ClientHttpResponse res) throws IOException {
        String body = new String(res.getBody().readAllBytes(), StandardCharsets.UTF_8);
        if (body.length() > 500) {
            body = body.substring(0, 500) + "...";
        }
        return new BitbucketException(res.getStatusCode().value(),
                "Bitbucket " + res.getStatusCode().value() + " for " + uri.getPath() + ": " + body);
    }

    private static <T> T call(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (ResourceAccessException e) {
            throw new BitbucketException("Bitbucket request failed: " + e.getMessage(), e);
        }
    }

    private static String trimSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private record Fetch(String body, URI redirect) {}
}
