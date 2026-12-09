package dev.reviewbot.bitbucket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.TestSupport;
import dev.reviewbot.host.CodeSearchHit;
import dev.reviewbot.host.HostComment;
import dev.reviewbot.host.PullRequestInfo;
import java.net.URI;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class BitbucketClientTest {

    private static final String API = "https://api.bitbucket.org/2.0";
    private static final String PR = API + "/repositories/acme/shop/pullrequests/7";

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    private BitbucketClient client(Map<String, String> props) {
        return BitbucketClient.forTesting(builder, TestSupport.bind("reviewbot.bitbucket", BitbucketProperties.class, props), new ObjectMapper());
    }

    @Test
    void sendsBearerTokenAndParsesPullRequest() {
        server.expect(requestTo(PR))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andRespond(withSuccess("""
                        {"id":7,"title":"Add login","description":"desc","state":"OPEN","draft":false,
                         "author":{"display_name":"Dana"},
                         "source":{"branch":{"name":"feature"},"commit":{"hash":"abc123def456"}},
                         "destination":{"branch":{"name":"main"},"commit":{"hash":"0000aaaa1111"}}}
                        """, MediaType.APPLICATION_JSON));

        PullRequestInfo pr = client(Map.of("reviewbot.bitbucket.access-token", "tok")).getPullRequest("acme", "shop", 7);

        assertThat(pr.title()).isEqualTo("Add login");
        assertThat(pr.sourceCommit()).isEqualTo("abc123def456");
        assertThat(pr.destinationBranch()).isEqualTo("main");
        assertThat(pr.author()).isEqualTo("Dana");
        server.verify();
    }

    @Test
    void usesBasicAuthWithApiToken() {
        server.expect(requestTo(PR))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Basic " + java.util.Base64.getEncoder()
                        .encodeToString("me@example.com:api-tok".getBytes())))
                .andRespond(withSuccess("{\"id\":7}", MediaType.APPLICATION_JSON));
        client(Map.of("reviewbot.bitbucket.username", "me@example.com", "reviewbot.bitbucket.api-token", "api-tok"))
                .getPullRequest("acme", "shop", 7);
        server.verify();
    }

    @Test
    void followsDiffRedirectOnSameHostWithAuthAndDropsAuthForOtherHosts() {
        server.expect(requestTo(PR + "/diff"))
                .andRespond(withStatus(HttpStatus.FOUND).location(URI.create(API + "/repositories/acme/shop/diff/acme/shop:abc%0Ddef?from_pullrequest_id=7")));
        server.expect(requestTo(API + "/repositories/acme/shop/diff/acme/shop:abc%0Ddef?from_pullrequest_id=7"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer tok"))
                .andRespond(withStatus(HttpStatus.TEMPORARY_REDIRECT).location(URI.create("https://cdn.example.com/diff.txt")));
        server.expect(requestTo("https://cdn.example.com/diff.txt"))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess("diff --git a/x b/x\n", MediaType.TEXT_PLAIN));

        String diff = client(Map.of("reviewbot.bitbucket.access-token", "tok")).getDiff("acme", "shop", 7);

        assertThat(diff).startsWith("diff --git");
        server.verify();
    }

    @Test
    void fileContentEncodesPathSegmentsAndReturnsEmptyOn404() {
        server.expect(requestTo(API + "/repositories/acme/shop/src/abc/src/my%20dir/A.java"))
                .andRespond(withSuccess("class A {}", MediaType.TEXT_PLAIN));
        server.expect(requestTo(API + "/repositories/acme/shop/src/abc/REVIEWBOT.md")).andRespond(withResourceNotFound());

        BitbucketClient c = client(Map.of());
        assertThat(c.getFileContent("acme", "shop", "abc", "src/my dir/A.java")).contains("class A {}");
        assertThat(c.getFileContent("acme", "shop", "abc", "REVIEWBOT.md")).isEmpty();
        server.verify();
    }

    @Test
    void listsCommentsAcrossPages() {
        server.expect(requestTo(PR + "/comments?pagelen=100")).andRespond(withSuccess("""
                {"values":[{"id":1,"content":{"raw":"hi"}}],"next":"%s/comments?pagelen=100&page=2"}
                """.formatted(PR), MediaType.APPLICATION_JSON));
        server.expect(requestTo(PR + "/comments?pagelen=100&page=2")).andRespond(withSuccess("""
                {"values":[{"id":2,"content":{"raw":"inline"},"inline":{"path":"A.java","to":5},"deleted":false}]}
                """, MediaType.APPLICATION_JSON));

        List<HostComment> comments = client(Map.of()).listComments("acme", "shop", 7);

        assertThat(comments).extracting(HostComment::id).containsExactly(1L, 2L);
        assertThat(comments.get(1).inlinePath()).isEqualTo("A.java");
        assertThat(comments.get(1).inlineLine()).isEqualTo(5);
        assertThat(comments.get(0).inlinePath()).isNull();
    }

    @Test
    void inlineCommentSendsOnlyTo() {
        server.expect(requestTo(PR + "/comments"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.content.raw").value("hello"))
                .andExpect(jsonPath("$.inline.path").value("src/A.java"))
                .andExpect(jsonPath("$.inline.to").value(12))
                .andExpect(jsonPath("$.inline.from").doesNotExist())
                .andRespond(withSuccess("{\"id\":55}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(PR + "/comments/55"))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.content.raw").value("updated"))
                .andRespond(withSuccess("{\"id\":55}", MediaType.APPLICATION_JSON));

        BitbucketClient c = client(Map.of());
        assertThat(c.createInlineComment("acme", "shop", 7, "src/A.java", 12, "hello")).isEqualTo(55);
        c.updateComment("acme", "shop", 7, 55, "updated");
        server.verify();
    }

    @Test
    void codeSearchParsesSegmentsAndErrorsCarryStatus() {
        server.expect(requestTo(API + "/workspaces/acme/search/code?search_query=findUser%20repo%3Ashop&pagelen=3"))
                .andRespond(withSuccess("""
                        {"values":[{"file":{"path":"src/Ctrl.java"},"content_matches":[{"lines":[
                          {"line":42,"segments":[{"text":"svc."},{"text":"findUser","match":true},{"text":"(id);"}]}]}]}]}
                        """, MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/workspaces/acme/search/code?search_query=other%20repo%3Ashop&pagelen=3"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).body("{\"error\":{\"message\":\"Search not enabled\"}}"));

        BitbucketClient c = client(Map.of());
        List<CodeSearchHit> hits = c.searchCode("acme", "shop", "findUser", 3);
        assertThat(hits).singleElement().satisfies(h -> {
            assertThat(h.path()).isEqualTo("src/Ctrl.java");
            assertThat(h.lines()).containsExactly(new CodeSearchHit.MatchLine(42, "svc.findUser(id);"));
        });
        assertThatThrownBy(() -> c.searchCode("acme", "shop", "other", 3))
                .isInstanceOfSatisfying(BitbucketException.class, e -> assertThat(e.status()).isEqualTo(403));
    }

    @Test
    void repliesWithParentRangeDiffDescriptionAndResolve() {
        server.expect(requestTo(PR + "/comments"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(jsonPath("$.content.raw").value("answer"))
                .andExpect(jsonPath("$.parent.id").value(55))
                .andRespond(withSuccess("{\"id\":56}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(API + "/repositories/acme/shop/diff/bbb222..aaa111"))
                .andRespond(withSuccess("diff --git a/x b/x\n", MediaType.TEXT_PLAIN));
        server.expect(requestTo(PR))
                .andExpect(method(HttpMethod.PUT))
                .andExpect(jsonPath("$.title").value("Title"))
                .andExpect(jsonPath("$.description").value("New description"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));
        server.expect(requestTo(PR + "/comments/55/resolve"))
                .andExpect(method(HttpMethod.POST))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        BitbucketClient c = client(Map.of());
        assertThat(c.createReply("acme", "shop", 7, 55, "answer")).isEqualTo(56);
        assertThat(c.getCommitRangeDiff("acme", "shop", "aaa111", "bbb222")).contains("diff --git a/x b/x\n");
        c.updateDescription("acme", "shop", 7, "Title", "New description");
        c.resolveComment("acme", "shop", 7, 55);
        server.verify();
    }

    @Test
    void commentsCarryParentAndAuthor() {
        server.expect(requestTo(PR + "/comments?pagelen=100")).andRespond(withSuccess("""
                {"values":[{"id":2,"content":{"raw":"why?"},"parent":{"id":1},"user":{"display_name":"Dana"},
                            "inline":{"path":"src/A.java","to":4}}]}
                """, MediaType.APPLICATION_JSON));
        HostComment c = client(Map.of()).listComments("acme", "shop", 7).getFirst();
        assertThat(c.parentId()).isEqualTo(1L);
        assertThat(c.author()).isEqualTo("Dana");
        assertThat(c.isInline()).isTrue();
        server.verify();
    }
}
