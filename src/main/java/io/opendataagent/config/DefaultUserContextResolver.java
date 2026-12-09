package io.opendataagent.config;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Default pluggable {@link UserContextResolver} supporting three security modes configured via
 * {@code data-agent.security.user-context-mode}:
 * <ul>
 *   <li>{@code header} (default local quickstart): parses {@code X-User-Context} JSON and
 *       {@code X-User-Tenant} / {@code X-User-Plant-Area} / {@code X-User-Department} headers.</li>
 *   <li>{@code signed}: verifies {@code X-User-Context-Signature} (HMAC-SHA256 over raw
 *       {@code X-User-Context} header, hex or Base64/Base64URL encoded) using
 *       {@code data-agent.security.user-context-secret}. Fails closed (returns empty map) on
 *       missing/invalid signature or blank secret; never trusts unsigned shortcut headers.</li>
 *   <li>{@code jwt}: verifies an HS256 {@code Authorization: Bearer <token>} JWT using
 *       {@code data-agent.security.user-context-secret}, validates {@code exp}/{@code nbf},
 *       and extracts verified claims. Fails closed on any error; never trusts client {@code X-User-*} headers.</li>
 * </ul>
 */
@Slf4j
@Component
public class DefaultUserContextResolver implements UserContextResolver {

    public static final String MODE_HEADER = "header";
    public static final String MODE_SIGNED = "signed";
    public static final String MODE_JWT = "jwt";

    public static final String HEADER_USER_CONTEXT = "X-User-Context";
    public static final String HEADER_USER_CONTEXT_SIGNATURE = "X-User-Context-Signature";
    public static final String HEADER_AUTHORIZATION = "Authorization";

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final Set<String> IGNORED_JWT_CLAIMS = Set.of("exp", "iat", "nbf", "jti");

    private final String mode;
    private final String secret;

    public DefaultUserContextResolver() {
        this(MODE_HEADER, "");
    }

    @Autowired
    public DefaultUserContextResolver(
            @Value("${data-agent.security.user-context-mode:header}") String mode,
            @Value("${data-agent.security.user-context-secret:}") String secret) {
        this.mode = (mode == null || mode.isBlank())
                ? MODE_HEADER
                : mode.trim().toLowerCase(Locale.ROOT);
        this.secret = secret == null ? "" : secret.trim();
        if ((MODE_SIGNED.equals(this.mode) || MODE_JWT.equals(this.mode)) && this.secret.isEmpty()) {
            log.warn("[Security] user-context-mode={} configured without user-context-secret; "
                    + "all user contexts will fail-closed (empty) until a secret is set.", this.mode);
        }
    }

    public String getMode() {
        return mode;
    }

    @Override
    public Map<String, String> resolve(HttpServletRequest request) {
        if (request == null) {
            return Map.of();
        }
        return switch (mode) {
            case MODE_HEADER -> resolveFromHeaders(request);
            case MODE_SIGNED -> resolveFromSignedHeader(request);
            case MODE_JWT -> resolveFromJwt(request);
            default -> {
                log.warn("[Security] Unsupported user-context-mode '{}'; failing closed with empty context.", mode);
                yield Map.of();
            }
        };
    }

    private Map<String, String> resolveFromHeaders(HttpServletRequest req) {
        Map<String, String> ctx = new LinkedHashMap<>();
        String jsonHeader = req.getHeader(HEADER_USER_CONTEXT);
        if (jsonHeader != null && !jsonHeader.isBlank()) {
            parseJsonIntoMap(jsonHeader.trim(), ctx);
        }
        putHeaderIfPresent(req, "X-User-Tenant", "tenantId", ctx);
        putHeaderIfPresent(req, "X-User-Plant-Area", "plantArea", ctx);
        putHeaderIfPresent(req, "X-User-Department", "department", ctx);
        return Collections.unmodifiableMap(ctx);
    }

    private Map<String, String> resolveFromSignedHeader(HttpServletRequest req) {
        if (secret.isEmpty()) {
            log.warn("[Security] Rejecting signed user context: user-context-secret is empty (fail-closed).");
            return Map.of();
        }
        String rawContext = req.getHeader(HEADER_USER_CONTEXT);
        String signature = req.getHeader(HEADER_USER_CONTEXT_SIGNATURE);
        if (rawContext == null || rawContext.isBlank() || signature == null || signature.isBlank()) {
            log.warn("[Security] Missing {} or {} in signed mode (fail-closed).",
                    HEADER_USER_CONTEXT, HEADER_USER_CONTEXT_SIGNATURE);
            return Map.of();
        }
        if (!verifyHmacSignature(secret, rawContext, signature.trim())) {
            log.warn("[Security] Invalid {} for {} (fail-closed).",
                    HEADER_USER_CONTEXT_SIGNATURE, HEADER_USER_CONTEXT);
            return Map.of();
        }
        Map<String, String> ctx = new LinkedHashMap<>();
        parseJsonIntoMap(rawContext.trim(), ctx);
        return Collections.unmodifiableMap(ctx);
    }

    private Map<String, String> resolveFromJwt(HttpServletRequest req) {
        if (secret.isEmpty()) {
            log.warn("[Security] Rejecting JWT user context: user-context-secret is empty (fail-closed).");
            return Map.of();
        }
        String authHeader = req.getHeader(HEADER_AUTHORIZATION);
        if (authHeader == null || !authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            log.warn("[Security] Missing Bearer Authorization header in jwt mode (fail-closed).");
            return Map.of();
        }
        String token = authHeader.substring(7).trim();
        String[] parts = token.split("\\.");
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            log.warn("[Security] Malformed JWT structure (fail-closed).");
            return Map.of();
        }

        try {
            String headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            JSONObject header = JSON.parseObject(headerJson);
            if (header == null || !"HS256".equals(header.getString("alg"))) {
                log.warn("[Security] Unsupported or missing JWT alg (only HS256 is accepted; fail-closed).");
                return Map.of();
            }

            String signingInput = parts[0] + "." + parts[1];
            byte[] expectedMac = hmacSha256(secret, signingInput);
            byte[] providedMac = Base64.getUrlDecoder().decode(parts[2]);
            if (!MessageDigest.isEqual(expectedMac, providedMac)) {
                log.warn("[Security] Invalid JWT HS256 signature (fail-closed).");
                return Map.of();
            }

            String payloadJson = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
            JSONObject claims = JSON.parseObject(payloadJson);
            if (claims == null) {
                return Map.of();
            }

            long nowSec = System.currentTimeMillis() / 1000L;
            Long exp = claims.getLong("exp");
            if (exp != null && exp < nowSec) {
                log.warn("[Security] Expired JWT token (fail-closed).");
                return Map.of();
            }
            Long nbf = claims.getLong("nbf");
            if (nbf != null && nbf > nowSec) {
                log.warn("[Security] JWT token not yet valid (nbf; fail-closed).");
                return Map.of();
            }

            Map<String, String> ctx = new LinkedHashMap<>();
            Object nestedCtx = claims.get("userContext");
            if (nestedCtx instanceof Map<?, ?> nestedMap) {
                nestedMap.forEach((k, v) -> {
                    if (k != null && v != null && !String.valueOf(v).isBlank()) {
                        ctx.put(String.valueOf(k).trim(), String.valueOf(v).trim());
                    }
                });
            }
            claims.forEach((k, v) -> {
                if (k == null || v == null || IGNORED_JWT_CLAIMS.contains(k) || "userContext".equals(k)) {
                    return;
                }
                if (v instanceof Map<?, ?> || v instanceof Iterable<?>) {
                    return;
                }
                String str = String.valueOf(v).trim();
                if (!str.isBlank()) {
                    ctx.putIfAbsent(k.trim(), str);
                }
            });
            return Collections.unmodifiableMap(ctx);
        } catch (Exception e) {
            log.warn("[Security] Failed to parse or verify JWT token (fail-closed): {}", e.getMessage());
            return Map.of();
        }
    }

    private static void parseJsonIntoMap(String jsonText, Map<String, String> target) {
        try {
            JSONObject obj = JSON.parseObject(jsonText);
            if (obj != null) {
                obj.forEach((k, v) -> {
                    if (k != null && v != null && !String.valueOf(v).isBlank()) {
                        target.put(k.trim(), String.valueOf(v).trim());
                    }
                });
            }
        } catch (Exception ignored) {
            // Ignore malformed JSON; RLS fail-closed check will handle missing keys
        }
    }

    private static void putHeaderIfPresent(HttpServletRequest req,
                                           String headerName,
                                           String key,
                                           Map<String, String> target) {
        String val = req.getHeader(headerName);
        if (val != null && !val.isBlank()) {
            target.putIfAbsent(key, val.trim());
        }
    }

    static boolean verifyHmacSignature(String secret, String payload, String signature) {
        String normalized = signature;
        if (normalized.regionMatches(true, 0, "sha256=", 0, 7)) {
            normalized = normalized.substring(7).trim();
        }
        try {
            byte[] expected = hmacSha256(secret, payload);
            byte[] expectedHex = HexFormat.of().formatHex(expected).getBytes(StandardCharsets.UTF_8);
            byte[] actualLower = normalized.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            if (MessageDigest.isEqual(expectedHex, actualLower)) {
                return true;
            }
            byte[] expectedB64 = Base64.getEncoder().encode(expected);
            byte[] actualRaw = normalized.getBytes(StandardCharsets.UTF_8);
            if (MessageDigest.isEqual(expectedB64, actualRaw)) {
                return true;
            }
            byte[] expectedB64Url = Base64.getUrlEncoder().withoutPadding().encode(expected);
            return MessageDigest.isEqual(expectedB64Url, actualRaw);
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    public static String signHmacSha256Hex(String secret, String payload) {
        try {
            return HexFormat.of().formatHex(hmacSha256(secret, payload));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", e);
        }
    }

    public static byte[] hmacSha256(String secret, String payload) throws GeneralSecurityException {
        Mac mac = Mac.getInstance(HMAC_SHA256);
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
        return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
    }
}
