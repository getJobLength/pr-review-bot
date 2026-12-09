package dev.reviewbot.bitbucket;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class WebhookSignatureVerifierTest {

    private static final byte[] BODY = "{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8);

    @Test
    void acceptsKnownTestVector() {
        // Well-known HMAC-SHA256 test vector (key "key").
        byte[] body = "The quick brown fox jumps over the lazy dog".getBytes(StandardCharsets.UTF_8);
        String header = "sha256=f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8";
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier("key");
        assertThat(verifier.sign(body)).isEqualTo(header);
        assertThat(verifier.verify(body, header)).isTrue();
        assertThat(verifier.verify(body, header.toUpperCase().replace("SHA256=", "sha256="))).isTrue();
        assertThat(verifier.verify(body, "  " + header + " ")).isTrue();
    }

    @Test
    void matchesIndependentHmacComputation() throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec("s3cr3t".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String header = "sha256=" + java.util.HexFormat.of().formatHex(mac.doFinal(BODY));
        assertThat(new WebhookSignatureVerifier("s3cr3t").verify(BODY, header)).isTrue();
    }

    @Test
    void rejectsWrongSecretTamperedBodyAndMalformedHeaders() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier("secret");
        String good = verifier.sign(BODY);
        assertThat(new WebhookSignatureVerifier("other").verify(BODY, good)).isFalse();
        assertThat(verifier.verify("{\"hello\":\"w0rld\"}".getBytes(StandardCharsets.UTF_8), good)).isFalse();
        assertThat(verifier.verify(BODY, null)).isFalse();
        assertThat(verifier.verify(BODY, "")).isFalse();
        assertThat(verifier.verify(BODY, "sha1=" + good.substring(7))).isFalse();
        assertThat(verifier.verify(BODY, "sha256=zz")).isFalse();
        assertThat(verifier.verify(BODY, "sha256=" + good.substring(7, 40))).isFalse();
    }

    @Test
    void withoutSecretNothingVerifies() {
        WebhookSignatureVerifier verifier = new WebhookSignatureVerifier("");
        assertThat(verifier.hasSecret()).isFalse();
        assertThat(verifier.verify(BODY, "sha256=00")).isFalse();
    }
}
