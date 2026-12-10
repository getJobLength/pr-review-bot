package dev.reviewbot.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.reviewbot.host.CodeSearchHit;
import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.review.Finding;
import dev.reviewbot.review.Markers;
import dev.reviewbot.review.ReviewOutcome;
import dev.reviewbot.review.Severity;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpMethod;

/**
 * {@link PullRequestHost} for GitHub (github.com and Enterprise Server). The summary is an issue comment that is edited
 * in place; inline findings are posted together as one pull-request review; the result is also published as a check
 * run when enabled.
 */
public class GitHubHost implements PullRequestHost {

    public static final String PLATFORM = "github";
    private static final Logger log = LoggerFactory.getLogger(GitHubHost.class);
    private static final int MAX_PAGES = 30;
    private static final int MAX_CHECK_SUMMARY = 60_000;

    private final GitHubApi api;
    private final GitHubAppAuth auth;
    private final GitHubProperties properties;
    private final ObjectMapper mapper;

    public GitHubHost(GitHubApi api, GitHubAppAuth auth, GitHubProperties properties, ObjectMapper mapper) {
        this.api = api;
        this.auth = auth;
        this.properties = properties;
        this.mapper = mapper;
    }

    @Override
    public String platform() {
        return PLATFORM;
    }

    public GitHubAppAuth auth() {
        return auth;
    }

    // ---------------------------------------------------------------- reading

    @Override
    public PullRequestInfo getPullRequest(PrRef ref) {
        JsonNode pr = json(get(ref, pull(ref).build().toUri(), null), "pull request " + ref);
        return new PullRequestInfo(
                ref.owner(),
                ref.repo(),
                pr.path("number").asLong(ref.number()),
                pr.path("title").asText(""),
                pr.path("body").asText(""),
                pr.path("user").path("login").asText(""),
                pr.path("state").asText(""),
                pr.path("draft").asBoolean(false),
                pr.path("head").path("ref").asText(""),
                pr.path("head").path("sha").asText(""),
                pr.path("base").path("ref").asText(""),
                pr.path("base").path("sha").asText(""));
    }

    @Override
    public String getDiff(PrRef ref, PullRequestInfo pr) {
        if (!"files".equalsIgnoreCase(properties.diffSource())) {
            GitHubApi.Response response = get(ref, pull(ref).build().toUri(), "application/vnd.github.diff");
            if (response.ok()) {
                return response.body();
            }
            // 406/422: diff too large for the diff media type; the files API still works (with per-file limits).
            log.info("Diff for {} unavailable (HTTP {}); building it from the files API", ref, response.status());
        }
        return diffFromFiles(ref);
    }

    /** Rebuilds a git-style unified diff from {@code GET /pulls/{n}/files} (paginated, 100 per page). */
    String diffFromFiles(PrRef ref) {
        StringBuilder diff = new StringBuilder();
        forEachPage(ref, pull(ref).pathSegment("files").queryParam("per_page", 100).build().toUri(), file -> {
            String name = file.path("filename").asText();
            String status = file.path("status").asText("modified");
            String previous = file.path("previous_filename").asText(name);
            String patch = file.path("patch").asText(null);
            boolean added = status.equals("added");
            boolean removed = status.equals("removed");
            diff.append("diff --git a/").append(previous).append(" b/").append(name).append('\n');
            if (added) {
                diff.append("new file mode 100644\n");
            } else if (removed) {
                diff.append("deleted file mode 100644\n");
            } else if (status.equals("renamed") && !previous.equals(name)) {
                diff.append("rename from ").append(previous).append("\nrename to ").append(name).append('\n');
            }
            if (patch == null) {
                // Binary, or too large for GitHub to include a patch.
                diff.append("Binary files a/").append(previous).append(" and b/").append(name).append(" differ\n");
                return;
            }
            diff.append("--- ").append(added ? "/dev/null" : "a/" + previous).append('\n');
            diff.append("+++ ").append(removed ? "/dev/null" : "b/" + name).append('\n');
            diff.append(patch);
            if (!patch.endsWith("\n")) {
                diff.append('\n');
            }
        });
        return diff.toString();
    }

    @Override
    public Optional<String> getFileContent(PrRef ref, String commit, String path) {
        var b = repo(ref).pathSegment("contents");
        for (String segment : path.split("/")) {
            if (!segment.isEmpty()) {
                b.pathSegment(segment);
            }
        }
        GitHubApi.Response response = get(ref, b.queryParam("ref", commit).build().toUri(), "application/vnd.github.raw+json");
        if (response.status() == 404) {
            return Optional.empty();
        }
        return Optional.of(GitHubApi.check(response, "contents of " + path).body());
    }

    @Override
    public List<HostComment> listComments(PrRef ref) {
        List<HostComment> result = new ArrayList<>();
        forEachPage(ref, repo(ref).pathSegment("issues", String.valueOf(ref.number()), "comments")
                .queryParam("per_page", 100).build().toUri(),
                c -> result.add(new HostComment(c.path("id").asLong(), c.path("body").asText(""), null, null, false,
                        null, c.path("user").path("login").asText(""))));
        forEachPage(ref, pull(ref).pathSegment("comments").queryParam("per_page", 100).build().toUri(),
                c -> result.add(new HostComment(c.path("id").asLong(), c.path("body").asText(""),
                        c.path("path").asText(null), c.path("line").isNumber() ? c.path("line").asInt() : null, false,
                        c.path("in_reply_to_id").isNumber() ? c.path("in_reply_to_id").asLong() : null,
                        c.path("user").path("login").asText(""))));
        return result;
    }

    /** Thread replies for review comments ({@code POST /pulls/{n}/comments/{id}/replies}); conversation comments otherwise. */
    @Override
    public long replyToComment(PrRef ref, HostComment threadRoot, String markdown) {
        if (!threadRoot.isInline()) {
            return createComment(ref, markdown);
        }
        URI uri = pull(ref).pathSegment("comments", String.valueOf(threadRoot.id()), "replies").build().toUri();
        return json(send(ref, HttpMethod.POST, uri, mapper.createObjectNode().put("body", markdown)), "reply to comment")
                .path("id").asLong(-1);
    }

    /** {@code GET /compare/{from}...{to}} as a diff: the changes pushed since the last review. */
    @Override
    public Optional<String> getIncrementalDiff(PrRef ref, String fromCommit, String toCommit) {
        URI uri = repo(ref).pathSegment("compare", fromCommit + "..." + toCommit).build().toUri();
        GitHubApi.Response response = get(ref, uri, "application/vnd.github.diff");
        if (!response.ok()) {
            log.info("Compare {}...{} for {} failed (HTTP {})", fromCommit, toCommit, ref, response.status());
            return Optional.empty();
        }
        return Optional.of(response.body());
    }

    @Override
    public boolean updateDescription(PrRef ref, PullRequestInfo pr, String description) {
        GitHubApi.check(send(ref, HttpMethod.PATCH, pull(ref).build().toUri(),
                mapper.createObjectNode().put("body", description)), "update description");
        return true;
    }

    /** Resolves the bot's unresolved review threads through the GraphQL API (REST has no endpoint for it). */
    @Override
    public int resolveBotComments(PrRef ref) {
        int resolved = 0;
        for (JsonNode thread : reviewThreads(ref)) {
            String firstBody = thread.path("comments").path("nodes").path(0).path("body").asText("");
            if (thread.path("isResolved").asBoolean(true) || Markers.findingFingerprint(firstBody).isEmpty()) {
                continue;
            }
            if (resolveThreadId(ref, thread.path("id").asText())) {
                resolved++;
            }
        }
        return resolved;
    }

    /**
     * Thread ids by root comment id, filled by {@link #resolvedThreadRoots} so that resolving several threads in one
     * run does not query all threads again for each one.
     */
    private final java.util.Map<PrRef, java.util.Map<Long, String>> threadIds = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<PrRef, java.util.Map<Long, String>> eldest) {
                    return size() > 64; // a long-running server sees many PRs; only recent runs need their ids
                }
            });

    @Override
    public java.util.Set<Long> resolvedThreadRoots(PrRef ref) {
        java.util.Set<Long> ids = new java.util.HashSet<>();
        java.util.Map<Long, String> byRoot = new java.util.concurrent.ConcurrentHashMap<>();
        for (JsonNode thread : reviewThreads(ref)) {
            long root = thread.path("comments").path("nodes").path(0).path("databaseId").asLong();
            if (thread.path("isResolved").asBoolean(false)) {
                ids.add(root);
            } else {
                byRoot.put(root, thread.path("id").asText());
            }
        }
        threadIds.put(ref, byRoot);
        return ids;
    }

    @Override
    public boolean resolveThread(PrRef ref, HostComment root) {
        String id = threadIds.getOrDefault(ref, java.util.Map.of()).get(root.id());
        if (id != null) {
            return resolveThreadId(ref, id);
        }
        for (JsonNode thread : reviewThreads(ref)) {
            if (thread.path("comments").path("nodes").path(0).path("databaseId").asLong() == root.id()) {
                return thread.path("isResolved").asBoolean(false) || resolveThreadId(ref, thread.path("id").asText());
            }
        }
        return false;
    }

    /** All review threads of the pull request, following GraphQL paging. */
    private List<JsonNode> reviewThreads(PrRef ref) {
        List<JsonNode> threads = new ArrayList<>();
        String after = null;
        for (int page = 0; page < 50; page++) {
            ObjectNode query = mapper.createObjectNode();
            query.put("query", """
                    query($owner: String!, $name: String!, $number: Int!, $after: String) {
                      repository(owner: $owner, name: $name) {
                        pullRequest(number: $number) {
                          reviewThreads(first: 100, after: $after) {
                            nodes { id isResolved comments(first: 1) { nodes { databaseId body } } }
                            pageInfo { hasNextPage endCursor }
                          }
                        }
                      }
                    }""");
            ObjectNode variables = query.putObject("variables").put("owner", ref.owner()).put("name", ref.repo())
                    .put("number", ref.number());
            if (after == null) {
                variables.putNull("after");
            } else {
                variables.put("after", after);
            }
            JsonNode connection = graphql(ref, query).path("data").path("repository").path("pullRequest").path("reviewThreads");
            connection.path("nodes").forEach(threads::add);
            JsonNode pageInfo = connection.path("pageInfo");
            if (!pageInfo.path("hasNextPage").asBoolean(false)) {
                break;
            }
            after = pageInfo.path("endCursor").asText();
        }
        return threads;
    }

    private boolean resolveThreadId(PrRef ref, String threadId) {
        ObjectNode mutation = mapper.createObjectNode();
        mutation.put("query", "mutation($id: ID!) { resolveReviewThread(input: {threadId: $id}) { thread { id } } }");
        mutation.putObject("variables").put("id", threadId);
        try {
            graphql(ref, mutation);
            return true;
        } catch (RuntimeException e) {
            log.warn("Resolving thread {} on {} failed: {}", threadId, ref, e.getMessage());
            return false;
        }
    }

    private JsonNode graphql(PrRef ref, ObjectNode body) {
        JsonNode json = json(api.send(HttpMethod.POST, api.graphqlUri(), auth.authorization(ref.owner(), ref.repo()),
                null, body), "GraphQL");
        if (json.has("errors") && json.path("errors").size() > 0) {
            throw new GitHubException(200, "GraphQL error: " + json.path("errors").path(0).path("message").asText());
        }
        return json;
    }

    @Override
    public boolean supportsRichMarkdown() {
        return true;
    }

    /**
     * GitHub code search ({@code GET /search/code}) with text matches. GitHub does not return line numbers, so match
     * lines carry 0. Search covers the default branch only and has a low rate limit; callers treat failures as "no
     * results".
     */
    @Override
    public List<CodeSearchHit> searchCode(PrRef ref, String query, int limit) {
        URI uri = api.uri().pathSegment("search", "code")
                .queryParam("q", "{q}")
                .queryParam("per_page", Math.max(1, Math.min(limit, 100)))
                .encode()
                .buildAndExpand(query + " repo:" + ref.owner() + "/" + ref.repo())
                .toUri();
        JsonNode json = json(get(ref, uri, "application/vnd.github.text-match+json"), "code search");
        List<CodeSearchHit> hits = new ArrayList<>();
        for (JsonNode item : json.path("items")) {
            List<CodeSearchHit.MatchLine> lines = new ArrayList<>();
            for (JsonNode match : item.path("text_matches")) {
                for (String line : match.path("fragment").asText("").split("\n")) {
                    if (!line.isBlank()) {
                        lines.add(new CodeSearchHit.MatchLine(0, line));
                    }
                }
            }
            hits.add(new CodeSearchHit(item.path("path").asText(), lines));
            if (hits.size() >= limit) {
                break;
            }
        }
        return hits;
    }

    // ---------------------------------------------------------------- writing

    @Override
    public long createComment(PrRef ref, String markdown) {
        URI uri = repo(ref).pathSegment("issues", String.valueOf(ref.number()), "comments").build().toUri();
        ObjectNode body = mapper.createObjectNode().put("body", markdown);
        return json(send(ref, HttpMethod.POST, uri, body), "create comment").path("id").asLong(-1);
    }

    @Override
    public void updateComment(PrRef ref, long commentId, String markdown) {
        URI uri = repo(ref).pathSegment("issues", "comments", String.valueOf(commentId)).build().toUri();
        GitHubApi.check(send(ref, HttpMethod.PATCH, uri, mapper.createObjectNode().put("body", markdown)), "update comment");
    }

    /**
     * Posts all findings as one review ({@code event: COMMENT}, {@code side: RIGHT}). If GitHub rejects the batch
     * (typically 422 because one line is not part of the diff), each comment is retried as its own review so one bad
     * anchor does not lose the others.
     */
    @Override
    public List<InlineComment> postInlineComments(PrRef ref, PullRequestInfo pr, List<InlineComment> comments) {
        GitHubApi.Response response = postReview(ref, pr, comments);
        if (response.ok()) {
            return List.of();
        }
        log.warn("Batch review for {} rejected (HTTP {}); posting comments individually", ref, response.status());
        List<InlineComment> failed = new ArrayList<>();
        for (InlineComment c : comments) {
            GitHubApi.Response single = postReview(ref, pr, List.of(c));
            if (!single.ok()) {
                log.warn("Inline comment on {}:{} rejected (HTTP {})", c.finding().path(), c.finding().line(), single.status());
                failed.add(c);
            }
        }
        return failed;
    }

    private GitHubApi.Response postReview(PrRef ref, PullRequestInfo pr, List<InlineComment> comments) {
        ObjectNode body = mapper.createObjectNode();
        if (!pr.sourceCommit().isBlank()) {
            body.put("commit_id", pr.sourceCommit());
        }
        body.put("event", "COMMENT");
        body.put("body", comments.size() == 1 ? "" : "🤖 " + comments.size() + " inline comment(s) from the AI review.");
        ArrayNode list = body.putArray("comments");
        for (InlineComment c : comments) {
            ObjectNode o = list.addObject();
            o.put("path", c.finding().path());
            o.put("line", c.finding().line());
            o.put("side", "RIGHT");
            o.put("body", c.body());
        }
        return send(ref, HttpMethod.POST, pull(ref).pathSegment("reviews").build().toUri(), body);
    }

    /** A completed check run on the head commit summarising the review. */
    @Override
    public void publishStatus(PrRef ref, PullRequestInfo pr, ReviewOutcome outcome) {
        if (!properties.checkRun() || pr.sourceCommit().isBlank()) {
            return;
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("name", properties.checkRunName());
        body.put("head_sha", pr.sourceCommit());
        body.put("status", "completed");
        body.put("conclusion", conclusion(outcome));
        ObjectNode output = body.putObject("output");
        long critical = outcome.findings().stream().filter(f -> f.severity() == Severity.CRITICAL).count();
        String findingsTitle = outcome.findings().isEmpty() ? "No issues found"
                : outcome.findings().size() + " finding(s)" + (critical > 0 ? ", " + critical + " critical" : "");
        output.put("title", outcome.reviewErrors() > 0
                ? "Review incomplete: " + outcome.reviewErrors() + " batch(es) failed"
                        + (outcome.findings().isEmpty() ? "" : "; " + findingsTitle)
                : findingsTitle);
        StringBuilder summary = new StringBuilder();
        for (Finding f : outcome.findings()) {
            summary.append("- ").append(f.severity().emoji()).append(" `").append(f.path()).append(':').append(f.line())
                    .append("` ").append(f.title()).append('\n');
        }
        if (outcome.reviewErrors() > 0) {
            summary.append("Some files could not be reviewed because the model call failed; see the workflow or server logs.\n");
        }
        if (summary.isEmpty()) {
            summary.append("The AI review found no issues at or above ").append(outcome.minSeverity().label()).append(" severity.");
        }
        output.put("summary", summary.length() > MAX_CHECK_SUMMARY ? summary.substring(0, MAX_CHECK_SUMMARY) : summary.toString());
        GitHubApi.check(send(ref, HttpMethod.POST, repo(ref).pathSegment("check-runs").build().toUri(), body), "create check run");
    }

    @Override
    public void publishSkipped(PrRef ref, PullRequestInfo pr, String title, String text) {
        if (!properties.checkRun() || pr.sourceCommit().isBlank()) {
            return;
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("name", properties.checkRunName());
        body.put("head_sha", pr.sourceCommit());
        body.put("status", "completed");
        body.put("conclusion", "neutral");
        body.putObject("output").put("title", title).put("summary", text);
        try {
            GitHubApi.check(send(ref, HttpMethod.POST, repo(ref).pathSegment("check-runs").build().toUri(), body),
                    "create check run");
        } catch (RuntimeException e) {
            log.warn("Could not create the skipped check run on {}: {}", ref, e.getMessage());
        }
    }

    String conclusion(ReviewOutcome outcome) {
        if (outcome.reviewErrors() > 0 && outcome.findings().isEmpty()) {
            return "neutral";
        }
        String failOn = properties.checkRunFailOn() == null ? "none" : properties.checkRunFailOn().toLowerCase(Locale.ROOT);
        if (!failOn.equals("none")) {
            Severity threshold = Severity.parse(failOn);
            if (outcome.findings().stream().anyMatch(f -> f.severity().atLeast(threshold))) {
                return "failure";
            }
            return outcome.reviewErrors() > 0 ? "neutral" : "success";
        }
        return outcome.findings().isEmpty() && outcome.reviewErrors() == 0 ? "success" : "neutral";
    }

    // ---------------------------------------------------------------- plumbing

    // ---------------------------------------------------------------- repository notes (an issue per note)

    static final String NOTE_LABEL = "reviewbot";

    private static String noteMarker(String key) {
        return "<!-- reviewbot:note " + key + " -->";
    }

    /** The issue that holds a note: labelled {@value #NOTE_LABEL} and carrying the note's marker (lowest number wins). */
    private Optional<JsonNode> noteIssue(PrRef ref, String key) {
        URI uri = repo(ref).pathSegment("issues").queryParam("labels", NOTE_LABEL).queryParam("state", "all")
                .queryParam("per_page", 100).build().toUri();
        List<JsonNode> found = new ArrayList<>();
        forEachPage(ref, uri, issue -> {
            if (issue.path("pull_request").isMissingNode() && issue.path("body").asText("").contains(noteMarker(key))) {
                found.add(issue);
            }
        });
        return found.stream().min(java.util.Comparator.comparingLong(i -> i.path("number").asLong()));
    }

    @Override
    public Optional<String> readRepoNote(PrRef ref, String key) {
        return noteIssue(ref, key).map(i -> i.path("body").asText("").replace(noteMarker(key), "").strip());
    }

    @Override
    public boolean writeRepoNote(PrRef ref, String key, String title, String markdown) {
        String body = markdown.strip() + "\n\n" + noteMarker(key);
        Optional<JsonNode> issue = noteIssue(ref, key);
        if (issue.isPresent()) {
            URI uri = repo(ref).pathSegment("issues", issue.get().path("number").asText()).build().toUri();
            GitHubApi.check(send(ref, HttpMethod.PATCH, uri, mapper.createObjectNode().put("body", body)), "update note");
            return true;
        }
        ObjectNode label = mapper.createObjectNode().put("name", NOTE_LABEL).put("color", "8250df")
                .put("description", "Managed by the AI review bot");
        GitHubApi.Response created = send(ref, HttpMethod.POST, repo(ref).pathSegment("labels").build().toUri(), label);
        if (created.status() >= 300 && created.status() != 422) { // 422: the label already exists
            log.warn("Could not create the {} label on {}: HTTP {}", NOTE_LABEL, ref, created.status());
        }
        ObjectNode create = mapper.createObjectNode().put("title", title).put("body", body);
        create.putArray("labels").add(NOTE_LABEL);
        GitHubApi.check(send(ref, HttpMethod.POST, repo(ref).pathSegment("issues").build().toUri(), create), "create note");
        return true;
    }

    private org.springframework.web.util.UriComponentsBuilder repo(PrRef ref) {
        return api.uri().pathSegment("repos", ref.owner(), ref.repo());
    }

    private org.springframework.web.util.UriComponentsBuilder pull(PrRef ref) {
        return repo(ref).pathSegment("pulls", String.valueOf(ref.number()));
    }

    private GitHubApi.Response get(PrRef ref, URI uri, String accept) {
        return api.send(HttpMethod.GET, uri, auth.authorization(ref.owner(), ref.repo()), accept, null);
    }

    private GitHubApi.Response send(PrRef ref, HttpMethod method, URI uri, Object body) {
        return api.send(method, uri, auth.authorization(ref.owner(), ref.repo()), null, body);
    }

    private void forEachPage(PrRef ref, URI first, Consumer<JsonNode> each) {
        URI next = first;
        for (int page = 0; next != null && page < MAX_PAGES; page++) {
            GitHubApi.Response response = GitHubApi.check(get(ref, next, null), next.getPath());
            json(response, next.getPath()).forEach(each);
            next = GitHubApi.nextLink(response.headers());
        }
    }

    private JsonNode json(GitHubApi.Response response, String what) {
        GitHubApi.check(response, what);
        try {
            return mapper.readTree(response.body());
        } catch (IOException e) {
            throw new GitHubException("Invalid JSON from GitHub for " + what, e);
        }
    }
}
