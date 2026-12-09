package dev.reviewbot.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.client.ExpectedCount.between;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.TestSupport;
import dev.reviewbot.config.ReviewBotProperties;
import dev.reviewbot.context.ChangedFilesContextProvider;
import dev.reviewbot.context.CodeSearchContextProvider;
import dev.reviewbot.context.ContextAssembler;
import dev.reviewbot.context.RepoGuidelinesLoader;
import dev.reviewbot.host.PrRef;
import dev.reviewbot.llm.JsonSchema;
import dev.reviewbot.llm.LlmProvider;
import dev.reviewbot.llm.ProviderRegistry;
import dev.reviewbot.review.CommentFormatter;
import dev.reviewbot.review.Finding;
import dev.reviewbot.review.FindingMerger;
import dev.reviewbot.review.Markers;
import dev.reviewbot.review.ReviewEngine;
import dev.reviewbot.review.ReviewOutcome;
import dev.reviewbot.review.ReviewPublisher;
import dev.reviewbot.review.ReviewSchemas;
import dev.reviewbot.review.ReviewStrategies;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.http.client.MockClientHttpRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.client.RequestMatcher;
import org.springframework.web.client.RestClient;

/** Full review run against a mocked GitHub API and a fake model: no network, no API keys. */
class GitHubEndToEndTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String API = "https://api.github.com";
    private static final String REPO = API + "/repos/octo/shop";
    private static final String PULL = REPO + "/pulls/7";
    private static final String SRC = "abc123def456";
    private static final String DST = "0000aaaa1111";
    private static final String JAVA = "src/main/java/com/acme/UserService.java";
    private static final PrRef REF = new PrRef("octo", "shop", 7);

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();
    private final Map<String, JsonNode> posted = new ConcurrentHashMap<>();

    @AfterEach
    void close() {
        executor.close();
    }

    private final LlmProvider fakeModel = new LlmProvider() {
        @Override
        public String name() {
            return "fake-model";
        }

        @Override
        public JsonNode completeJson(String system, String user, JsonSchema schema) {
            try {
                if (schema.name().equals(ReviewSchemas.SUMMARY.name())) {
                    return M.readTree("""
                            {"overview":"Replaces the repository lookup with a raw SQL query.",
                             "walkthrough":[{"path":"%s","summary":"Builds SQL from the id"}],
                             "risk":"high","risk_rationale":"Touches data access."}
                            """.formatted(JAVA));
                }
                return M.readTree("""
                        {"findings":[
                          {"path":"%1$s","line":13,"severity":"critical","category":"security",
                           "title":"SQL injection through the id parameter","body":"The id is concatenated into SQL.",
                           "suggestion":"User u = repo.queryById(id);"},
                          {"path":"%1$s","line":19,"severity":"major","category":"bug",
                           "title":"Possible NullPointerException when the user is missing","body":"u may be null.","suggestion":null}
                        ]}
                        """.formatted(JAVA));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    };

    private ReviewEngine engine(GitHubProperties github) {
        ReviewBotProperties properties = TestSupport.properties(Map.of(
                "reviewbot.providers.fake.type", "fake",
                "reviewbot.review.providers", "fake",
                "reviewbot.summary.providers", "fake"));
        ProviderRegistry registry = new ProviderRegistry(properties, (name, config) -> fakeModel, d -> { });
        ContextAssembler context = new ContextAssembler(List.of(
                new ChangedFilesContextProvider(properties.context().maxFileTokens()),
                new CodeSearchContextProvider(8, 3)), properties.context().maxContextTokens());
        return new ReviewEngine(properties, new ReviewStrategies(properties, registry, executor, new FindingMerger()),
                new RepoGuidelinesLoader(properties.context().guidelineFiles()), context,
                new ReviewPublisher(new CommentFormatter(new Markers("html-comment"), properties.review().triggerPhrase()), true),
                executor);
    }

    private RequestMatcher capture(String key) {
        return request -> posted.put(key, M.readTree(((MockClientHttpRequest) request).getBodyAsString(StandardCharsets.UTF_8)));
    }

    @Test
    void reviewsPullRequestPostingSummaryCommentOneReviewAndCheckRun() {
        GitHubProperties github = TestSupport.bind("reviewbot.github", GitHubProperties.class,
                Map.of("reviewbot.github.token", "ghp_test"));
        GitHubApi api = GitHubApi.forTesting(builder, github);
        GitHubHost host = new GitHubHost(api, new GitHubAppAuth(api, github, M, Clock.systemUTC()), github, M);

        server.expect(once(), requestTo(PULL)).andExpect(header(HttpHeaders.ACCEPT, GitHubApi.JSON))
                .andRespond(withSuccess("""
                        {"number":7,"title":"Use SQL for user lookup","body":"Faster.","state":"open","draft":false,
                         "user":{"login":"dana"},"head":{"ref":"feature","sha":"%s"},"base":{"ref":"main","sha":"%s"}}
                        """.formatted(SRC, DST), MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(PULL)).andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github.diff"))
                .andRespond(withSuccess(TestSupport.resource("/diffs/simple.diff"), MediaType.TEXT_PLAIN));
        server.expect(once(), requestTo(REPO + "/issues/7/comments?per_page=100"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(PULL + "/comments?per_page=100"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(REPO + "/contents/.reviewbot.yml?ref=" + DST))
                .andRespond(withSuccess("instructions: Treat any string-built SQL as critical.\n", MediaType.TEXT_PLAIN));
        server.expect(once(), requestTo(REPO + "/contents/REVIEWBOT.md?ref=" + DST)).andRespond(withResourceNotFound());
        server.expect(once(), requestTo(REPO + "/contents/" + JAVA + "?ref=" + SRC))
                .andRespond(withSuccess("package com.acme;\npublic class UserService {}\n", MediaType.TEXT_PLAIN));
        server.expect(between(0, 20), requestTo(startsWith(API + "/search/code")))
                .andRespond(withSuccess("{\"items\":[]}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(PULL + "/reviews")).andExpect(method(HttpMethod.POST)).andExpect(capture("review"))
                .andRespond(withSuccess("{\"id\":1}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(REPO + "/issues/7/comments")).andExpect(method(HttpMethod.POST))
                .andExpect(capture("summary")).andRespond(withSuccess("{\"id\":2}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(REPO + "/check-runs")).andExpect(method(HttpMethod.POST)).andExpect(capture("check"))
                .andRespond(withSuccess("{\"id\":3}", MediaType.APPLICATION_JSON));

        ReviewOutcome outcome = engine(github).run(host, REF, new ReviewEngine.Options(false, false));

        server.verify();
        assertThat(outcome.findings()).extracting(Finding::line).containsExactly(13, 16); // 19 snapped to 16
        JsonNode review = posted.get("review");
        assertThat(review.path("commit_id").asText()).isEqualTo(SRC);
        assertThat(review.path("comments")).hasSize(2).allSatisfy(c -> {
            assertThat(c.path("path").asText()).isEqualTo(JAVA);
            assertThat(c.path("side").asText()).isEqualTo("RIGHT");
        });
        assertThat(review.path("comments").get(0).path("body").asText())
                .contains("```suggestion\nUser u = repo.queryById(id);\n```", "<!-- reviewbot:finding ");
        assertThat(posted.get("summary").path("body").asText())
                .contains("Replaces the repository lookup", "<!-- reviewbot:summary commit=" + SRC + " -->");
        assertThat(posted.get("check").path("conclusion").asText()).isEqualTo("neutral");
        assertThat(posted.get("check").path("head_sha").asText()).isEqualTo(SRC);
    }
}
