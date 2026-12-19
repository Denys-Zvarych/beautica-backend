package com.beautica.migration;

import com.beautica.TestPostgresImage;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B671 (R-BQ10) — V278/V279 content on a private container: migrate to V277, seed users WITH password hashes, migrate
 * the rest, then assert the contract (nullable hash, CHECKs, uniques, cascades) and that the seeded rows are untouched.
 */
@DisplayName("V278 / V279 — social identity tables and nullable password_hash (B671)")
class V278V279MigrationIT {

    private static PostgreSQLContainer<?> postgres;
    private static JdbcTemplate jdbc;
    private static final UUID SEEDED_USER = UUID.randomUUID();

    @BeforeAll
    static void migrateWithSeed() {
        postgres = new PostgreSQLContainer<>(TestPostgresImage.IMAGE);
        postgres.start();
        var dataSource = new DriverManagerDataSource(postgres.getJdbcUrl(), postgres.getUsername(),
                postgres.getPassword());
        jdbc = new JdbcTemplate(dataSource);

        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target("277").load().migrate();
        jdbc.update("INSERT INTO users (id, email, password_hash, role, is_active, created_at, updated_at) "
                + "VALUES (?, 'seed@example.com', '$2a$04$seededhashvalue', 'CLIENT', true, now(), now())", SEEDED_USER);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
    }

    @AfterAll
    static void stop() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    private static UUID newUser(String hash) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, email, password_hash, role, is_active, created_at, updated_at) "
                + "VALUES (?, ?, ?, 'CLIENT', true, now(), now())", id, id + "@example.com", hash);
        return id;
    }

    private static void insertIdentity(UUID userId, String provider, String subject) {
        jdbc.update("INSERT INTO user_identity (id, user_id, provider, subject, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, now(), now())", UUID.randomUUID(), userId, provider, subject);
    }

    private static final String TICKET_INSERT = "INSERT INTO social_signup_ticket (id, token_hash, purpose, "
            + "matched_user_id, provider, subject, expires_at, created_at) VALUES (?, ?, ?, ?, ?, 's', now(), now())";

    @Test
    @DisplayName("existing users keep their password hash; password_hash is now nullable")
    void should_keepSeededRows_and_allowNullHash() {
        assertThat(jdbc.queryForObject("SELECT password_hash FROM users WHERE id = ?", String.class, SEEDED_USER))
                .isEqualTo("$2a$04$seededhashvalue");
        assertThat(jdbc.queryForObject("SELECT is_nullable FROM information_schema.columns "
                + "WHERE table_name = 'users' AND column_name = 'password_hash'", String.class)).isEqualTo("YES");
        assertThat(newUser(null)).isNotNull();
    }

    @Test
    @DisplayName("user_identity: provider CHECK, two uniques, cascade on user delete")
    void should_enforceUserIdentityContract() {
        UUID user = newUser("x");
        assertThatThrownBy(() -> insertIdentity(user, "FACEBOOK", "f-1"))
                .isInstanceOf(DataIntegrityViolationException.class);

        insertIdentity(user, "GOOGLE", "g-1");
        assertThatThrownBy(() -> insertIdentity(newUser("x"), "GOOGLE", "g-1"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ux_user_identity_provider_subject");
        assertThatThrownBy(() -> insertIdentity(user, "GOOGLE", "g-2"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ux_user_identity_user_provider");

        jdbc.update("DELETE FROM users WHERE id = ?", user);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_identity WHERE user_id = ?", Integer.class, user))
                .isZero();
    }

    @Test
    @DisplayName("social_signup_ticket: purpose/provider CHECKs, match CHECK, hash unique, cascade")
    void should_enforceTicketContract() {
        UUID user = newUser("x");
        assertThatThrownBy(() -> jdbc.update(TICKET_INSERT, UUID.randomUUID(), "1".repeat(64), "OTHER", null, "GOOGLE"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(TICKET_INSERT, UUID.randomUUID(), "2".repeat(64), "SIGNUP", null, "FB"))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(TICKET_INSERT, UUID.randomUUID(), "3".repeat(64), "ACCOUNT_EXISTS", null,
                "GOOGLE")).hasMessageContaining("ck_social_ticket_match");

        jdbc.update(TICKET_INSERT, UUID.randomUUID(), "4".repeat(64), "ACCOUNT_EXISTS", user, "GOOGLE");
        assertThatThrownBy(() -> jdbc.update(TICKET_INSERT, UUID.randomUUID(), "4".repeat(64), "SIGNUP", null,
                "GOOGLE")).isInstanceOf(DataIntegrityViolationException.class);

        jdbc.update("DELETE FROM users WHERE id = ?", user);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM social_signup_ticket WHERE token_hash = ?",
                Integer.class, "4".repeat(64))).isZero();
    }

    @Test
    @DisplayName("format CHECKs reject a bad replay kind, a non-hex or upper-case hash and negative failed_attempts")
    void should_rejectBadKindAndBadHash() {
        String guard = "INSERT INTO auth_replay_guard (key_hash, kind, expires_at) VALUES (?, ?, now())";

        assertThatThrownBy(() -> jdbc.update(guard, "5".repeat(64), "SOMETHING_ELSE"))
                .hasMessageContaining("ck_auth_replay_guard_kind");
        assertThatThrownBy(() -> jdbc.update(guard, "Z".repeat(64), "APPLE_EVENT"))
                .hasMessageContaining("ck_auth_replay_guard_hash");
        assertThatThrownBy(() -> jdbc.update(guard, "A".repeat(64), "APPLE_EVENT"))
                .hasMessageContaining("ck_auth_replay_guard_hash");
        assertThatThrownBy(() -> jdbc.update(TICKET_INSERT, UUID.randomUUID(), "G".repeat(64), "SIGNUP", null, "GOOGLE"))
                .hasMessageContaining("ck_social_ticket_hash");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO social_signup_ticket (id, token_hash, purpose, provider, "
                + "subject, failed_attempts, expires_at) VALUES (?, ?, 'SIGNUP', 'GOOGLE', 's', -1, now())",
                UUID.randomUUID(), "6".repeat(64))).hasMessageContaining("ck_social_ticket_failed_attempts");
    }

    @Test
    @DisplayName("created_at / updated_at default to now(); the matched-user partial index exists")
    void should_defaultTimestampsAndIndexMatchedUser() {
        UUID user = newUser("x");
        jdbc.update("INSERT INTO user_identity (id, user_id, provider, subject) VALUES (?, ?, 'GOOGLE', 'dflt')",
                UUID.randomUUID(), user);
        jdbc.update("INSERT INTO social_signup_ticket (id, token_hash, purpose, provider, subject, expires_at) "
                + "VALUES (?, ?, 'SIGNUP', 'GOOGLE', 's', now())", UUID.randomUUID(), "7".repeat(64));

        assertThat(jdbc.queryForObject("SELECT count(*) FROM user_identity WHERE subject = 'dflt' "
                + "AND created_at IS NOT NULL AND updated_at IS NOT NULL", Integer.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM social_signup_ticket WHERE token_hash = ? "
                + "AND created_at IS NOT NULL", Integer.class, "7".repeat(64))).isOne();
        assertThat(jdbc.queryForObject("SELECT indexdef FROM pg_indexes WHERE indexname = "
                + "'ix_social_signup_ticket_matched_user'", String.class)).contains("matched_user_id IS NOT NULL");
    }

    @Test
    @DisplayName("auth_replay_guard: composite key (kind, key_hash) and the expires_at index exist")
    void should_haveReplayGuardKeyAndIndexes() {
        jdbc.update("INSERT INTO auth_replay_guard (key_hash, kind, expires_at) VALUES (?, 'GOOGLE_ID_TOKEN', now())",
                "9".repeat(64));
        jdbc.update("INSERT INTO auth_replay_guard (key_hash, kind, expires_at) VALUES (?, 'APPLE_NONCE', now())",
                "9".repeat(64));
        assertThatThrownBy(() -> jdbc.update("INSERT INTO auth_replay_guard (key_hash, kind, expires_at) "
                + "VALUES (?, 'APPLE_NONCE', now())", "9".repeat(64)))
                .isInstanceOf(DataIntegrityViolationException.class);

        List<String> indexes = jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE tablename IN "
                + "('auth_replay_guard','social_signup_ticket')", String.class);
        assertThat(indexes).contains("ix_auth_replay_guard_expires", "ix_social_signup_ticket_expires");
    }
}
