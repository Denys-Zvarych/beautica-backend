package com.beautica.auth.social;

import com.beautica.AbstractIntegrationTest;
import com.beautica.config.TestSecurityConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestSecurityConfig.class)
@DisplayName("UserIdentityRepository — unique keys and cascades on real Postgres (B671, D2)")
class UserIdentityRepositoryIT extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");

    @Autowired
    private UserIdentityRepository repository;

    private UUID insertUser(String password) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, is_active, email_verified) "
                + "VALUES (?, ?, ?, 'CLIENT', true, false)", id, id + "@example.com", password);
        return id;
    }

    private UserIdentity identity(UUID userId, SocialProvider provider, String subject) {
        return UserIdentity.link(userId, provider, subject, "ann@example.com", true, false, NOW);
    }

    @Test
    @DisplayName("lookup by (provider, subject), list and count by user")
    void should_findByProviderAndSubject() {
        UUID userId = insertUser(null);
        repository.saveAndFlush(identity(userId, SocialProvider.GOOGLE, "g-1"));

        assertThat(repository.findByProviderAndSubject(SocialProvider.GOOGLE, "g-1")).isPresent();
        assertThat(repository.findByProviderAndSubject(SocialProvider.APPLE, "g-1")).isEmpty();
        assertThat(repository.findAllByUserId(userId)).hasSize(1);
        assertThat(repository.countByUserId(userId)).isOne();
    }

    @Test
    @DisplayName("the same (provider, subject) cannot link two users")
    void should_rejectSecondUser_when_sameProviderSubject() {
        repository.saveAndFlush(identity(insertUser("x"), SocialProvider.GOOGLE, "g-2"));

        assertThatThrownBy(() -> repository.saveAndFlush(identity(insertUser("x"), SocialProvider.GOOGLE, "g-2")))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ux_user_identity_provider_subject");
    }

    @Test
    @DisplayName("one user cannot link two subjects of the same provider")
    void should_rejectSecondSubject_when_sameUserAndProvider() {
        UUID userId = insertUser("x");
        repository.saveAndFlush(identity(userId, SocialProvider.GOOGLE, "g-3"));

        assertThatThrownBy(() -> repository.saveAndFlush(identity(userId, SocialProvider.GOOGLE, "g-4")))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ux_user_identity_user_provider");
        repository.saveAndFlush(identity(userId, SocialProvider.APPLE, "a-1"));
        assertThat(repository.countByUserId(userId)).isEqualTo(2);
    }

    @Test
    @DisplayName("a social-only user (NULL password_hash) can be stored")
    void should_storeUserWithoutPassword() {
        UUID userId = insertUser(null);

        assertThat(jdbcTemplate.queryForObject("SELECT password_hash IS NULL FROM users WHERE id = ?", Boolean.class,
                userId)).isTrue();
    }

    @Test
    @DisplayName("deleting the user cascades to its identities and its ACCOUNT_EXISTS tickets")
    void should_cascadeOnUserDelete() {
        UUID userId = insertUser("x");
        repository.saveAndFlush(identity(userId, SocialProvider.GOOGLE, "g-5"));
        jdbcTemplate.update("INSERT INTO social_signup_ticket (id, token_hash, purpose, matched_user_id, provider, "
                + "subject, expires_at, created_at) VALUES (?, ?, 'ACCOUNT_EXISTS', ?, 'GOOGLE', 'g-5', now(), now())",
                UUID.randomUUID(), "c".repeat(64), userId);

        jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM user_identity WHERE user_id = ?", Integer.class,
                userId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM social_signup_ticket WHERE matched_user_id = ?",
                Integer.class, userId)).isZero();
    }
}
