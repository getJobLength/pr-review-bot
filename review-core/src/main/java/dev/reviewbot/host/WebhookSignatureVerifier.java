package dev.reviewbot.host;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Verifies webhook signatures of the form {@code sha256=<hex HMAC-SHA256 of the raw body>}, as sent by Bitbucket Cloud
 * ({@code X-Hub-Signature}) and GitHub ({@code X-Hub-Signature-256}).
 */
public final class WebhookSignatureVerifier {

    private static final String PREFIX = "sha256=";

    private final byte[] secret;

    public WebhookSignatureVerifier(String secret) {
        this.secret = secret == null ? null : secret.getBytes(StandardCharsets.UTF_8);
    }

    public boolean hasSecret() {
        return secret != null && secret.length > 0;
    }

    public boolean verify(byte[] body, String signatureHeader) {
        if (!hasSecret() || signatureHeader == null) {
            return false;
        }
        String header = signatureHeader.strip();
        if (!header.toLowerCase(Locale.ROOT).startsWith(PREFIX)) {
            return false;
        }
        byte[] provided;
        try {
            provided = HexFormat.of().parseHex(header.substring(PREFIX.length()).toLowerCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(hmac(body), provided);
    }

    public String sign(byte[] body) {
        return PREFIX + HexFormat.of().formatHex(hmac(body));
    }

    private byte[] hmac(byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(body == null ? new byte[0] : body);
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
