package com.muleguard.privacy;

import com.muleguard.config.MuleGuardProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/**
 * Deterministic HMAC-SHA256 tokenizer that strips raw bank account IDs and PII
 * at the {@code com.muleguard.bank} boundary.
 */
@Component
public class HmacTokenizer {

    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();

    private final SecretKeySpec secretKeySpec;
    private final ThreadLocal<Mac> macThreadLocal;

    @Autowired
    public HmacTokenizer(MuleGuardProperties properties) {
        this(properties.getPrivacy().getHmacSalt());
    }

    public HmacTokenizer(String hmacSalt) {
        if (hmacSalt == null || hmacSalt.isBlank()) {
            throw new IllegalArgumentException("muleguard.privacy.hmac-salt must not be blank");
        }
        byte[] keyBytes = hmacSalt.getBytes(StandardCharsets.UTF_8);
        this.secretKeySpec = new SecretKeySpec(keyBytes, HMAC_ALGORITHM);
        this.macThreadLocal = ThreadLocal.withInitial(() -> {
            try {
                Mac mac = Mac.getInstance(HMAC_ALGORITHM);
                mac.init(secretKeySpec);
                return mac;
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("Failed to initialize HmacSHA256", e);
            }
        });
    }

    /**
     * Deterministically hashes {@code bankId + ":" + accountId} into a 64-char hex token.
     */
    public String tokenize(String bankId, String accountId) {
        if (bankId == null || accountId == null) {
            throw new IllegalArgumentException("bankId and accountId must not be null");
        }
        String payload = bankId + ":" + accountId;
        Mac mac = macThreadLocal.get();
        byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        return HEX.formatHex(digest);
    }
}
