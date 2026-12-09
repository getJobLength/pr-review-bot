package dev.reviewbot.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.TestSupport;
import dev.reviewbot.diff.DiffParser;
import dev.reviewbot.diff.FileDiff;
import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.host.PullRequestHost.InlineComment;
import dev.reviewbot.host.PullRequestInfo;
import dev.reviewbot.review.Category;
import dev.reviewbot.review.Finding;
import dev.reviewbot.review.ReviewOutcome;
import dev.reviewbot.review.Severity;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class GitHubHostTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String API = "https://ghe.example.com/api/v3";
    private static final String REPO = API + "/repos/octo/app";
    private static final String PULL = REPO + "/pulls/5";
    private static final PrRef REF = new PrRef("octo", "app", 5);
    private static final PullRequestInfo PR = new PullRequestInfo("octo", "app", 5, "t", "", "dana", "open", false,
            "feature", "headsha", "main", "basesha");

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final List<JsonNode> bodies = new CopyOnWriteArrayList<>();

    private GitHubHost host(Map<String, String> extra) {
        Map<String, String> props = new HashMap<>(Map.of("reviewbot.github.api-url", API, "reviewbot.github.token", "ghp_t"));
        props.putAll(extra);
        GitHubProperties properties = TestSupport.bind("reviewbot.github", GitHubProperties.class, props);
        GitHubApi api = GitHubApi.forTesting(builder, properties);
        return new GitHubHost(api, new GitHubAppAuth(api, properties, M, Clock.systemUTC()), properties, M);
    }

    private org.springframework.test.web.client.RequestMatcher capture() {
        return request -> bodies.add(M.readTree(((MockClientHttpRequest) request).getBodyAsString(StandardCharsets.UTF_8)));
    }

    private static Finding finding(int line, Severity severity) {
        return new Finding("src/App.java", line, severity, Category.BUG, "Problem on " + line, "body", null, List.of());
    }

    @Test
    void readsPullRequestFromEnterpriseApi() {
        server.expect(once(), requestTo(PULL)).andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer ghp_t"))
                .andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github+json"))
                .andRespond(withSuccess("""
                        {"number":5,"title":"Add feature","body":null,"state":"open","draft":true,"user":{"login":"dana"},
                         "head":{"ref":"feature","sha":"h1"},"base":{"ref":"main","sha":"b1"}}
                        """, MediaType.APPLICATION_JSON));
        PullRequestInfo pr = host(Map.of()).getPullRequest(REF);
        assertThat(pr.title()).isEqualTo("Add feature");
        assertThat(pr.description()).isEmpty();
        assertThat(pr.draft()).isTrue();
        assertThat(pr.sourceCommit()).isEqualTo("h1");
        assertThat(pr.destinationCommit()).isEqualTo("b1");
        server.verify();
    }

    @Test
    void tooLargeDiffFallsBackToPaginatedFilesApi() {
        server.expect(once(), requestTo(PULL)).andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github.diff"))
                .andRespond(withStatus(HttpStatus.NOT_ACCEPTABLE).body("{\"message\":\"diff too large\"}"));
        HttpHeaders link = new HttpHeaders();
        link.add(HttpHeaders.LINK, "<" + PULL + "/files?per_page=100&page=2>; rel=\"next\", <" + PULL
                + "/files?per_page=100&page=2>; rel=\"last\"");
        server.expect(once(), requestTo(PULL + "/files?per_page=100")).andRespond(withSuccess("""
                [{"filename":"src/App.java","status":"modified","patch":"@@ -1,2 +1,3 @@\\n a\\n+b\\n c"},
                 {"filename":"img/logo.png","status":"added"}]
                """, MediaType.APPLICATION_JSON).headers(link));
        server.expect(once(), requestTo(PULL + "/files?per_page=100&page=2")).andRespond(withSuccess("""
                [{"filename":"src/New.java","status":"renamed","previous_filename":"src/Old.java","patch":"@@ -1 +1 @@\\n-x\\n+y\\n"},
                 {"filename":"src/Gone.java","status":"removed","patch":"@@ -1 +0,0 @@\\n-z\\n"}]
                """, MediaType.APPLICATION_JSON));

        String diff = host(Map.of()).getDiff(REF, PR);
        server.verify();

        List<FileDiff> files = DiffParser.parse(diff);
        assertThat(files).extracting(FileDiff::path).containsExactly("src/App.java", "img/logo.png", "src/New.java", "src/Gone.java");
        assertThat(diff).contains("+++ b/src/App.java", "new file mode", "Binary files", "rename from src/Old.java",
                "+++ /dev/null");
        assertThat(files.get(0).addedLines()).containsExactly(2);
        assertThat(files.get(1).binary()).isTrue();
        assertThat(files.get(2).status()).isEqualTo(FileDiff.Status.RENAMED);
        assertThat(files.get(3).status()).isEqualTo(FileDiff.Status.DELETED);
    }

    @Test
    void fileContentUsesRawMediaTypeAndMissingFilesAreEmpty() {
        server.expect(once(), requestTo(REPO + "/contents/src/main/App.java?ref=headsha"))
                .andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github.raw+json"))
                .andRespond(withSuccess("class App {}", MediaType.TEXT_PLAIN));
        server.expect(once(), requestTo(REPO + "/contents/.reviewbot.yml?ref=basesha")).andRespond(withResourceNotFound());
        GitHubHost host = host(Map.of());
        assertThat(host.getFileContent(REF, "headsha", "src/main/App.java")).contains("class App {}");
        assertThat(host.getFileContent(REF, "basesha", ".reviewbot.yml")).isEmpty();
        server.verify();
    }

    @Test
    void listsIssueAndReviewCommentsAndEditsTheSummaryInPlace() {
        server.expect(once(), requestTo(REPO + "/issues/5/comments?per_page=100"))
                .andRespond(withSuccess("[{\"id\":1,\"body\":\"summary <!-- reviewbot:summary commit=a -->\"}]",
                        MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(PULL + "/comments?per_page=100"))
                .andRespond(withSuccess("[{\"id\":2,\"body\":\"inline\",\"path\":\"src/App.java\",\"line\":12}]",
                        MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(REPO + "/issues/5/comments")).andExpect(method(HttpMethod.POST)).andExpect(capture())
                .andRespond(withSuccess("{\"id\":77}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(REPO + "/issues/comments/1")).andExpect(method(HttpMethod.PATCH)).andExpect(capture())
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));

        GitHubHost host = host(Map.of());
        List<HostComment> comments = host.listComments(REF);
        assertThat(comments).extracting(HostComment::id).containsExactly(1L, 2L);
        assertThat(comments.get(1).inlinePath()).isEqualTo("src/App.java");
        assertThat(comments.get(1).inlineLine()).isEqualTo(12);
        assertThat(host.createComment(REF, "new")).isEqualTo(77);
        host.updateComment(REF, 1, "edited");
        server.verify();
        assertThat(bodies).extracting(b -> b.path("body").asText()).containsExactly("new", "edited");
    }

    @Test
    void inlineFindingsArePostedAsOneReviewOnTheRightSide() {
        server.expect(once(), requestTo(PULL + "/reviews")).andExpect(method(HttpMethod.POST)).andExpect(capture())
                .andRespond(withSuccess("{\"id\":9}", MediaType.APPLICATION_JSON));

        List<InlineComment> failed = host(Map.of()).postInlineComments(REF, PR, List.of(
                new InlineComment(finding(3, Severity.MAJOR), "first\n```suggestion\nfixed();\n```"),
                new InlineComment(finding(8, Severity.MINOR), "second")));

        server.verify();
        assertThat(failed).isEmpty();
        JsonNode review = bodies.getFirst();
        assertThat(review.path("event").asText()).isEqualTo("COMMENT");
        assertThat(review.path("commit_id").asText()).isEqualTo("headsha");
        assertThat(review.path("comments")).hasSize(2);
        JsonNode first = review.path("comments").get(0);
        assertThat(first.path("path").asText()).isEqualTo("src/App.java");
        assertThat(first.path("line").asInt()).isEqualTo(3);
        assertThat(first.path("side").asText()).isEqualTo("RIGHT");
        assertThat(first.path("body").asText()).contains("```suggestion\nfixed();\n```");
    }

    @Test
    void rejectedBatchIsRetriedPerCommentAndFailuresReported() {
        server.expect(once(), requestTo(PULL + "/reviews")).andExpect(capture())
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).body("{\"message\":\"line must be part of the diff\"}"));
        server.expect(once(), requestTo(PULL + "/reviews")).andExpect(capture())
                .andRespond(withSuccess("{\"id\":10}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(PULL + "/reviews")).andExpect(capture())
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY).body("{}"));

        InlineComment good = new InlineComment(finding(3, Severity.MAJOR), "good");
        InlineComment bad = new InlineComment(finding(99, Severity.MAJOR), "bad");
        List<InlineComment> failed = host(Map.of()).postInlineComments(REF, PR, List.of(good, bad));

        server.verify();
        assertThat(failed).containsExactly(bad);
        assertThat(bodies).extracting(b -> b.path("comments").size()).containsExactly(2, 1, 1);
    }

    @Test
    void checkRunSummarisesFindingsAndCanFailOnSeverity() {
        server.expect(once(), requestTo(REPO + "/check-runs")).andExpect(method(HttpMethod.POST)).andExpect(capture())
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));
        ReviewOutcome outcome = new ReviewOutcome(PR, null, null,
                List.of(finding(3, Severity.CRITICAL), finding(8, Severity.MINOR)), List.of(), 0, 0, 0, Severity.MINOR,
                "fake", null);

        host(Map.of("reviewbot.github.check-run-fail-on", "critical")).publishStatus(REF, PR, outcome);

        server.verify();
        JsonNode check = bodies.getFirst();
        assertThat(check.path("name").asText()).isEqualTo("AI review");
        assertThat(check.path("head_sha").asText()).isEqualTo("headsha");
        assertThat(check.path("conclusion").asText()).isEqualTo("failure");
        assertThat(check.path("output").path("title").asText()).isEqualTo("2 finding(s), 1 critical");
        assertThat(check.path("output").path("summary").asText()).contains("`src/App.java:3` Problem on 3");

        GitHubHost lenient = host(Map.of());
        assertThat(lenient.conclusion(outcome)).isEqualTo("neutral");
        assertThat(lenient.conclusion(ReviewOutcome.skipped(PR, "x"))).isEqualTo("success");
        ReviewOutcome incomplete = new ReviewOutcome(PR, null, null, List.of(finding(8, Severity.MINOR)), List.of(), 0, 0, 1,
                Severity.MINOR, "fake", null);
        assertThat(host(Map.of("reviewbot.github.check-run-fail-on", "critical")).conclusion(incomplete)).isEqualTo("neutral");
        host(Map.of("reviewbot.github.check-run", "false")).publishStatus(REF, PR, outcome); // no request
        server.verify();
    }

    @Test
    void incompleteReviewTitleStillReportsFindings() {
        server.expect(once(), requestTo(REPO + "/check-runs")).andExpect(capture())
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));
        ReviewOutcome incomplete = new ReviewOutcome(PR, null, null, List.of(finding(3, Severity.CRITICAL)), List.of(), 0, 0, 2,
                Severity.MINOR, "fake", null);
        host(Map.of("reviewbot.github.check-run-fail-on", "critical")).publishStatus(REF, PR, incomplete);
        server.verify();
        assertThat(bodies.getFirst().path("conclusion").asText()).isEqualTo("failure");
        assertThat(bodies.getFirst().path("output").path("title").asText())
                .isEqualTo("Review incomplete: 2 batch(es) failed; 1 finding(s), 1 critical");
    }

    @Test
    void codeSearchScopesToRepositoryAndReturnsFragments() {
        server.expect(once(), requestTo(API + "/search/code?q=UserService%20repo%3Aocto%2Fapp&per_page=3"))
                .andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github.text-match+json"))
                .andRespond(withSuccess("""
                        {"items":[{"path":"src/Caller.java","text_matches":[{"fragment":"new UserService(repo);\\nother"}]}]}
                        """, MediaType.APPLICATION_JSON));
        var hits = host(Map.of()).searchCode(REF, "UserService", 3);
        server.verify();
        assertThat(hits).singleElement().satisfies(h -> {
            assertThat(h.path()).isEqualTo("src/Caller.java");
            assertThat(h.lines()).extracting(l -> l.text()).containsExactly("new UserService(repo);", "other");
        });
    }

    @Test
    void linkHeaderParsing() {
        HttpHeaders h = new HttpHeaders();
        h.add(HttpHeaders.LINK, "<https://x/a?page=1>; rel=\"prev\", <https://x/a?page=3>; rel=\"next\"");
        assertThat(GitHubApi.nextLink(h)).hasToString("https://x/a?page=3");
        assertThat(GitHubApi.nextLink(new HttpHeaders())).isNull();
    }

    @Test
    void repliesInReviewThreadsAndAsConversationComments() {
        server.expect(once(), requestTo(PULL + "/comments/41/replies")).andExpect(method(HttpMethod.POST)).andExpect(capture())
                .andRespond(withSuccess("{\"id\":42}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(REPO + "/issues/5/comments")).andExpect(method(HttpMethod.POST)).andExpect(capture())
                .andRespond(withSuccess("{\"id\":43}", MediaType.APPLICATION_JSON));
        GitHubHost host = host(Map.of());
        assertThat(host.replyToComment(REF, new HostComment(41, "x", "src/App.java", 3, false), "thread answer")).isEqualTo(42);
        assertThat(host.replyToComment(REF, new HostComment(7, "x", null, null, false), "conversation answer")).isEqualTo(43);
        server.verify();
        assertThat(bodies).extracting(b -> b.path("body").asText()).containsExactly("thread answer", "conversation answer");
    }

    @Test
    void incrementalDiffUsesCompareAndDescriptionIsPatched() {
        server.expect(once(), requestTo(REPO + "/compare/aaa...bbb")).andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github.diff"))
                .andRespond(withSuccess("diff --git a/x b/x\n", MediaType.TEXT_PLAIN));
        server.expect(once(), requestTo(REPO + "/compare/old...bbb")).andRespond(withResourceNotFound());
        server.expect(once(), requestTo(PULL)).andExpect(method(HttpMethod.PATCH)).andExpect(capture())
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        GitHubHost host = host(Map.of());
        assertThat(host.getIncrementalDiff(REF, "aaa", "bbb")).contains("diff --git a/x b/x\n");
        assertThat(host.getIncrementalDiff(REF, "old", "bbb")).isEmpty();
        assertThat(host.updateDescription(REF, PR, "new body")).isTrue();
        server.verify();
        assertThat(bodies.getLast().path("body").asText()).isEqualTo("new body");
        assertThat(host.supportsRichMarkdown()).isTrue();
    }

    @Test
    void resolvesOnlyTheBotsOpenThreadsThroughGraphql() {
        server.expect(once(), requestTo("https://ghe.example.com/api/graphql")).andExpect(capture())
                .andRespond(withSuccess("""
                        {"data":{"repository":{"pullRequest":{"reviewThreads":{"nodes":[
                          {"id":"T1","isResolved":false,"comments":{"nodes":[{"body":"x <!-- reviewbot:finding ab12 -->"}]}},
                          {"id":"T2","isResolved":true,"comments":{"nodes":[{"body":"y <!-- reviewbot:finding cd34 -->"}]}},
                          {"id":"T3","isResolved":false,"comments":{"nodes":[{"body":"a human thread"}]}}]}}}}}
                        """, MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo("https://ghe.example.com/api/graphql")).andExpect(capture())
                .andRespond(withSuccess("{\"data\":{\"resolveReviewThread\":{\"thread\":{\"id\":\"T1\"}}}}", MediaType.APPLICATION_JSON));

        assertThat(host(Map.of()).resolveBotComments(REF)).isEqualTo(1);
        server.verify();
        assertThat(bodies.get(0).path("variables").path("number").asInt()).isEqualTo(5);
        assertThat(bodies.get(1).path("variables").path("id").asText()).isEqualTo("T1");
        assertThat(bodies.get(1).path("query").asText()).contains("resolveReviewThread");
    }

    @Test
    void findsResolvedThreadsAndResolvesOneByItsRootComment() {
        String page1 = """
                {"data":{"repository":{"pullRequest":{"reviewThreads":{"nodes":[
                  {"id":"T1","isResolved":false,"comments":{"nodes":[{"databaseId":41,"body":"a"}]}}],
                  "pageInfo":{"hasNextPage":true,"endCursor":"C1"}}}}}}
                """;
        String page2 = """
                {"data":{"repository":{"pullRequest":{"reviewThreads":{"nodes":[
                  {"id":"T2","isResolved":true,"comments":{"nodes":[{"databaseId":42,"body":"b"}]}}],
                  "pageInfo":{"hasNextPage":false,"endCursor":"C2"}}}}}}
                """;
        server.expect(once(), requestTo("https://ghe.example.com/api/graphql")).andExpect(capture())
                .andRespond(withSuccess(page1, MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo("https://ghe.example.com/api/graphql")).andExpect(capture())
                .andRespond(withSuccess(page2, MediaType.APPLICATION_JSON));
        // resolveThread uses the thread ids from the query above: only the mutation is sent.
        server.expect(once(), requestTo("https://ghe.example.com/api/graphql")).andExpect(capture())
                .andRespond(withSuccess("{\"data\":{}}", MediaType.APPLICATION_JSON));
        GitHubHost host = host(Map.of());

        assertThat(host.resolvedThreadRoots(REF)).containsExactly(42L);
        assertThat(host.resolveThread(REF, new HostComment(41, "a", "src/App.java", 3, false))).isTrue();
        server.verify();
        assertThat(bodies.get(1).path("variables").path("after").asText()).isEqualTo("C1");
        assertThat(bodies.getLast().path("variables").path("id").asText()).isEqualTo("T1");
    }

    @Test
    void repositoryNotesLiveInALabelledIssue() {
        String list = REPO + "/issues?labels=reviewbot&state=all&per_page=100";
        server.expect(once(), requestTo(list)).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(REPO + "/labels")).andExpect(method(HttpMethod.POST)).andExpect(capture())
                .andRespond(withStatus(HttpStatus.UNPROCESSABLE_ENTITY));
        server.expect(once(), requestTo(REPO + "/issues")).andExpect(method(HttpMethod.POST)).andExpect(capture())
                .andRespond(withSuccess("{\"number\":9}", MediaType.APPLICATION_JSON));
        String existing = """
                [{"number":3,"body":"unrelated issue"},
                 {"number":9,"body":"- `L1` Rule one\\n\\n<!-- reviewbot:note learnings -->"},
                 {"number":2,"pull_request":{},"body":"<!-- reviewbot:note learnings -->"}]
                """;
        server.expect(once(), requestTo(list)).andRespond(withSuccess(existing, MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(list)).andRespond(withSuccess(existing, MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(REPO + "/issues/9")).andExpect(method(HttpMethod.PATCH)).andExpect(capture())
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        GitHubHost host = host(Map.of());

        assertThat(host.writeRepoNote(REF, "learnings", "Review bot learnings", "- `L1` Rule one")).isTrue();
        assertThat(host.readRepoNote(REF, "learnings")).contains("- `L1` Rule one");
        assertThat(host.writeRepoNote(REF, "learnings", "Review bot learnings", "- `L2` Rule two")).isTrue();
        server.verify();
        assertThat(bodies.get(1).path("labels").get(0).asText()).isEqualTo("reviewbot");
        assertThat(bodies.get(1).path("body").asText()).endsWith("<!-- reviewbot:note learnings -->");
        assertThat(bodies.getLast().path("body").asText()).startsWith("- `L2` Rule two");
    }

    @Test
    void graphqlUrlForGithubDotCom() {
        GitHubProperties p = TestSupport.bind("reviewbot.github", GitHubProperties.class, Map.of());
        assertThat(GitHubApi.forTesting(RestClient.builder(), p).graphqlUri()).hasToString("https://api.github.com/graphql");
    }
}
