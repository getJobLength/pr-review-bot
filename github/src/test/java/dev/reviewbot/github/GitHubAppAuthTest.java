package dev.reviewbot.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.reviewbot.TestSupport;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class GitHubAppAuthTest {

    private static final ObjectMapper M = new ObjectMapper();
    private static final String API = "https://api.github.com";
    private static KeyPair keys;

    @BeforeAll
    static void generateKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keys = generator.generateKeyPair();
    }

    /** GitHub hands out PKCS#1 PEM files; derive one from the generated PKCS#8 key. */
    static String pkcs1Pem() {
        byte[] pkcs8 = keys.getPrivate().getEncoded();
        byte[] pkcs1 = Arrays.copyOfRange(pkcs8, 26, pkcs8.length); // fixed PKCS#8 header for 2048-bit RSA
        return "-----BEGIN RSA PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(pkcs1)
                + "\n-----END RSA PRIVATE KEY-----\n";
    }

    @Test
    void pkcs1KeysAreWrappedIntoPkcs8() {
        byte[] pkcs8 = keys.getPrivate().getEncoded();
        assertThat(AppJwt.pkcs1ToPkcs8(Arrays.copyOfRange(pkcs8, 26, pkcs8.length))).isEqualTo(pkcs8);
        assertThat(AppJwt.parsePrivateKey(pkcs1Pem()).getEncoded()).isEqualTo(pkcs8);
        String pkcs8Pem = "-----BEGIN PRIVATE KEY-----\\n" + Base64.getEncoder().encodeToString(pkcs8) + "\\n-----END PRIVATE KEY-----";
        assertThat(AppJwt.parsePrivateKey(pkcs8Pem).getEncoded()).isEqualTo(pkcs8); // literal \n from an env var
        assertThatThrownBy(() -> AppJwt.parsePrivateKey("not a key!")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void jwtIsSignedWithRs256AndHasGitHubClaims() throws Exception {
        Instant now = Instant.parse("2026-01-01T12:00:00Z");
        String jwt = AppJwt.create("12345", AppJwt.parsePrivateKey(pkcs1Pem()), now);
        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);
        Base64.Decoder d = Base64.getUrlDecoder();
        assertThat(M.readTree(d.decode(parts[0])).path("alg").asText()).isEqualTo("RS256");
        JsonNode claims = M.readTree(d.decode(parts[1]));
        assertThat(claims.path("iss").asText()).isEqualTo("12345");
        assertThat(claims.path("iat").asLong()).isEqualTo(now.getEpochSecond() - 60);
        assertThat(claims.path("exp").asLong()).isEqualTo(now.getEpochSecond() + 540);
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(keys.getPublic());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(d.decode(parts[2]))).isTrue();
    }

    /** Clock that tests can move forward. */
    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-01-01T12:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void installationTokenIsLookedUpExchangedAndCachedUntilNearExpiry() {
        MutableClock clock = new MutableClock();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        Map<String, String> props = new HashMap<>(Map.of("reviewbot.github.app-id", "12345",
                "reviewbot.github.private-key", pkcs1Pem()));
        GitHubProperties properties = TestSupport.bind("reviewbot.github", GitHubProperties.class, props);
        GitHubApi api = GitHubApi.forTesting(builder, properties);
        GitHubAppAuth auth = new GitHubAppAuth(api, properties, M, clock);
        List<String> jwts = new CopyOnWriteArrayList<>();

        server.expect(once(), requestTo(API + "/repos/octo/app/installation")).andExpect(method(HttpMethod.GET))
                .andExpect(request -> jwts.add(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)))
                .andExpect(header("X-GitHub-Api-Version", "2022-11-28"))
                .andRespond(withSuccess("{\"id\":42}", MediaType.APPLICATION_JSON));
        server.expect(times(2), requestTo(API + "/app/installations/42/access_tokens")).andExpect(method(HttpMethod.POST))
                .andExpect(request -> jwts.add(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION)))
                .andRespond(request -> withSuccess("{\"token\":\"ghs_token" + jwts.size() + "\",\"expires_at\":\""
                        + clock.now.plus(Duration.ofHours(1)) + "\"}", MediaType.APPLICATION_JSON).createResponse(request));

        String first = auth.authorization("octo", "app");
        assertThat(first).startsWith("Bearer ghs_token");
        clock.now = clock.now.plus(Duration.ofMinutes(50));
        assertThat(auth.authorization("Octo", "App")).isEqualTo(first); // cached; repo lookup is case-insensitive
        clock.now = clock.now.plus(Duration.ofMinutes(6)); // within five minutes of expiry: refresh
        assertThat(auth.authorization("octo", "app")).isNotEqualTo(first);

        server.verify();
        assertThat(jwts).allSatisfy(h -> assertThat(h).startsWith("Bearer ey"));
    }

    @Test
    void webhookInstallationIdSkipsTheLookupAndMissingInstallationIsExplained() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubProperties properties = TestSupport.bind("reviewbot.github", GitHubProperties.class, Map.of(
                "reviewbot.github.app-id", "1", "reviewbot.github.private-key", pkcs1Pem()));
        GitHubAppAuth auth = new GitHubAppAuth(GitHubApi.forTesting(builder, properties), properties, M, Clock.systemUTC());

        server.expect(once(), requestTo(API + "/app/installations/7/access_tokens"))
                .andRespond(withSuccess("{\"token\":\"ghs_x\"}", MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo(API + "/repos/other/repo/installation"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).body("{\"message\":\"Not Found\"}"));

        auth.rememberInstallation("octo", "app", 7);
        assertThat(auth.authorization("octo", "app")).isEqualTo("Bearer ghs_x");
        assertThatThrownBy(() -> auth.authorization("other", "repo"))
                .isInstanceOf(GitHubException.class).hasMessageContaining("is the app installed");
        server.verify();
    }

    @Test
    void personalTokenBypassesAppAuth() {
        GitHubProperties properties = TestSupport.bind("reviewbot.github", GitHubProperties.class,
                Map.of("reviewbot.github.token", "ghp_abc"));
        GitHubAppAuth auth = new GitHubAppAuth(GitHubApi.forTesting(RestClient.builder(), properties), properties, M,
                Clock.systemUTC());
        assertThat(auth.authorization("o", "r")).isEqualTo("Bearer ghp_abc");
        assertThat(properties.toString()).doesNotContain("ghp_abc");
    }
}
