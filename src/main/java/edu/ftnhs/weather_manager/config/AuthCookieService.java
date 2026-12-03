package edu.ftnhs.weather_manager.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;

/**
 * Signs and verifies the adminUser authentication cookie using HMAC-SHA256
 * so clients cannot forge admin identity by editing cookie values.
 */
@Component
public class AuthCookieService {

    private static final String HMAC_ALG = "HmacSHA256";
    private final byte[] secretKeyBytes;

    public AuthCookieService(@Value("${cookie.signing.secret:${vapid.private.key}}") String secret) {
        this.secretKeyBytes = secret.getBytes(StandardCharsets.UTF_8);
    }

    public String createSignedValue(String username) {
        String encodedUser = URLEncoder.encode(username, StandardCharsets.UTF_8);
        String signature = computeHmac(encodedUser);
        return encodedUser + "." + signature;
    }

    public String verifyAndExtractUsername(String cookieValue) {
        if (cookieValue == null || cookieValue.isBlank()) {
            return null;
        }
        int dotIdx = cookieValue.lastIndexOf('.');
        if (dotIdx <= 0 || dotIdx >= cookieValue.length() - 1) {
            return null;
        }
        String encodedUser = cookieValue.substring(0, dotIdx);
        String providedSig = cookieValue.substring(dotIdx + 1);
        String expectedSig = computeHmac(encodedUser);

        boolean valid = MessageDigest.isEqual(
                providedSig.getBytes(StandardCharsets.UTF_8),
                expectedSig.getBytes(StandardCharsets.UTF_8)
        );
        if (!valid) {
            return null;
        }
        return URLDecoder.decode(encodedUser, StandardCharsets.UTF_8);
    }

    private String computeHmac(String data) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secretKeyBytes, HMAC_ALG));
            byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to compute cookie HMAC", e);
        }
    }
}
