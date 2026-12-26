package com.beautica.auth.social.crypto;

import com.beautica.config.SocialAuthProperties;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * B674 (D10) — {@code APP_AUTH_SOCIAL_TOKEN_KEY} is mandatory when Apple is configured ({@code team-id} set) OR any
 * encrypted provider token is already stored (a ticket, an identity, a queued revocation): dropping the key must never
 * silently strand tokens that still need revoking. One startup {@code EXISTS} query, run only when the key is missing; with a key set, one more query checks that stored
 * tokens of another key version (a rotation) are still openable via {@code token-key-previous}.
 * Depends on {@link JdbcTemplate}, so Flyway has already migrated.
 */
@Component
public class SocialTokenKeyGuard {

    static final String ENCRYPTED_ROWS_SQL = """
            SELECT EXISTS (SELECT 1 FROM user_identity WHERE apple_refresh_token_enc IS NOT NULL)
                OR EXISTS (SELECT 1 FROM social_signup_ticket WHERE apple_refresh_token_enc IS NOT NULL)
                OR EXISTS (SELECT 1 FROM pending_provider_revocation)
            """;

    /**
     * One cheap query, run only when a key is configured: the distinct key-version bytes (first byte of the sealed
     * layout) of every stored token that is NOT the current version.
     */
    static final String FOREIGN_VERSIONS_SQL = """
            SELECT DISTINCT v FROM (
                SELECT get_byte(apple_refresh_token_enc, 0) AS v FROM user_identity
                    WHERE apple_refresh_token_enc IS NOT NULL
                UNION ALL
                SELECT get_byte(apple_refresh_token_enc, 0) FROM social_signup_ticket
                    WHERE apple_refresh_token_enc IS NOT NULL
                UNION ALL
                SELECT get_byte(token_enc, 0) FROM pending_provider_revocation
                UNION ALL
                SELECT get_byte(subject_enc, 0) FROM pending_provider_revocation
            ) t WHERE v <> ?
            ORDER BY v
            """;

    private final SocialAuthProperties properties;
    private final JdbcTemplate jdbc;

    public SocialTokenKeyGuard(SocialAuthProperties properties, JdbcTemplate jdbc) {
        this.properties = properties;
        this.jdbc = jdbc;
    }

    @PostConstruct
    void check() {
        assertKeyPresent(properties.apple().configured(), properties.tokenKey(),
                () -> Boolean.TRUE.equals(jdbc.queryForObject(ENCRYPTED_ROWS_SQL, Boolean.class)));
        if (!isBlank(properties.tokenKey())) {
            int current = properties.tokenKeyVersion();
            assertVersionsReadable(current, !isBlank(properties.tokenKeyPrevious()),
                    jdbc.queryForList(FOREIGN_VERSIONS_SQL, Integer.class, current));
        }
    }

    /**
     * Rotation stranding: stored tokens sealed under another version must be openable. Only {@code current − 1} is
     * (via {@code token-key-previous}); anything else, or the right version without a previous key, fails the boot.
     * Package-private: the rule, testable without a context.
     *
     * @param foreignVersions the distinct stored version bytes other than {@code current}
     */
    static void assertVersionsReadable(int current, boolean previousKeySet, List<Integer> foreignVersions) {
        if (foreignVersions.isEmpty()) {
            return;
        }
        if (foreignVersions.stream().anyMatch(v -> v != current - 1)) {
            throw new IllegalStateException("Stored provider tokens carry key versions " + foreignVersions
                    + " but token-key-version is " + current + ": only version " + (current - 1)
                    + " can be opened (via APP_AUTH_SOCIAL_TOKEN_KEY_PREVIOUS). Restore the matching version/keys");
        }
        if (!previousKeySet) {
            throw new IllegalStateException("Stored provider tokens are sealed under key version " + (current - 1)
                    + " but APP_AUTH_SOCIAL_TOKEN_KEY_PREVIOUS is not set: keep it until every token is re-sealed "
                    + "or revoked");
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Package-private: the rule, testable without a context. */
    static void assertKeyPresent(boolean appleConfigured, String tokenKey, BooleanSupplier encryptedRowsExist) {
        if (tokenKey != null && !tokenKey.isBlank()) {
            return;
        }
        if (appleConfigured) {
            throw new IllegalStateException("APP_AUTH_SOCIAL_TOKEN_KEY must be set when APP_AUTH_APPLE_TEAM_ID is set "
                    + "(generate: openssl rand -base64 32)");
        }
        if (encryptedRowsExist.getAsBoolean()) {
            throw new IllegalStateException("APP_AUTH_SOCIAL_TOKEN_KEY must be set: encrypted provider tokens or "
                    + "pending revocations exist in the database");
        }
    }
}
