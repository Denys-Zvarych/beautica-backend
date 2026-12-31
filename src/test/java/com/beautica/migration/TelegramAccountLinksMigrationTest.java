package com.beautica.migration;

import com.beautica.AbstractIntegrationTest;
import com.beautica.notification.telegram.account.TelegramAccountTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("V288-V292 — account Telegram link tables, outbox and feed types (phase 772)")
class TelegramAccountLinksMigrationTest extends AbstractIntegrationTest {

    @Autowired private PasswordEncoder passwordEncoder;

    private TelegramAccountTestSupport data() {
        return new TelegramAccountTestSupport(jdbcTemplate, passwordEncoder);
    }

    private void link(UUID userId, long chat, String status, int hashLength) {
        jdbcTemplate.update("INSERT INTO telegram_account_links (user_id, phone_hash, chat_id, status, linked_at, "
                + "status_changed_at) VALUES (?, ?, ?, ?, NOW(), NOW())", userId, new byte[hashLength], chat, status);
    }

    private void token(UUID userId, Long chat, boolean claimedAt, boolean finished) {
        byte[] hash = new byte[32];
        new java.util.Random().nextBytes(hash);
        jdbcTemplate.update("INSERT INTO telegram_account_link_tokens (token_hash, user_id, expires_at, "
                        + "claimed_chat_id, claimed_at, finished_at) VALUES (?, ?, NOW(), ?, "
                        + "CASE WHEN ? THEN NOW() END, CASE WHEN ? THEN NOW() END)",
                hash, userId, chat, claimedAt, finished);
    }

    @Test
    @DisplayName("link: one chat per account, one account per chat, status and hash length checked, cascades")
    void should_enforceLinkConstraints_when_inserting() {
        var data = data();
        UUID first = data.client().id();
        UUID second = data.client().id();
        link(first, 1L, "ACTIVE", 32);

        assertThatThrownBy(() -> link(first, 2L, "ACTIVE", 32)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> link(second, 1L, "ACTIVE", 32)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> link(second, 2L, "OFF", 32)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> link(second, 2L, "ACTIVE", 31)).isInstanceOf(DataIntegrityViolationException.class);

        token(first, null, false, false);
        jdbcTemplate.update("DELETE FROM users WHERE id = ?", first);
        assertThat(data.links(first)).isZero();
        assertThat(data.tokens(first)).isZero();
    }

    @Test
    @DisplayName("token: claim columns go together and finished needs a claim; booking delete cascades")
    void should_enforceTokenConstraints_when_inserting() {
        var data = data();
        var client = data.client();

        assertThatThrownBy(() -> token(client.id(), 5L, false, false))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> token(client.id(), null, false, true))
                .isInstanceOf(DataIntegrityViolationException.class);

        var booking = data.booking(client);
        token(client.id(), null, false, false);
        jdbcTemplate.update("UPDATE telegram_account_link_tokens SET booking_id = ?", booking.bookingId());
        jdbcTemplate.update("DELETE FROM bookings WHERE id = ?", booking.bookingId());
        assertThat(data.tokens(client.id())).isZero();
    }

    private void question(UUID userId, Long chat, Integer hashLength, boolean provedAt, UUID bookingId,
                          boolean finished) {
        byte[] hash = new byte[32];
        new java.util.Random().nextBytes(hash);
        jdbcTemplate.update("INSERT INTO telegram_account_link_tokens (token_hash, user_id, expires_at, booking_id, "
                        + "claimed_chat_id, claimed_at, finished_at, question_phone_hash, question_phone_proved_at) "
                        + "VALUES (?, ?, NOW(), ?, ?, CASE WHEN ? THEN NOW() END, CASE WHEN ? THEN NOW() END, ?, "
                        + "CASE WHEN ? THEN NOW() END)",
                hash, userId, bookingId, chat, chat != null, finished,
                hashLength == null ? null : new byte[hashLength], provedAt);
    }

    @Test
    @DisplayName("question row: hash and date together, a chat, no booking, not finished, one per chat and account")
    void should_enforceQuestionConstraints_when_inserting() {
        var data = data();
        var client = data.client();
        var other = data.client();
        UUID booking = data.booking(client).bookingId();

        refused(() -> question(client.id(), 7L, 32, false, null, false), "chk_tg_account_token_question_pair");
        refused(() -> question(client.id(), 7L, null, true, null, false), "chk_tg_account_token_question_pair");
        refused(() -> question(client.id(), null, 32, true, null, false), "chk_tg_account_token_question");
        refused(() -> question(client.id(), 7L, 32, true, booking, false), "chk_tg_account_token_question");
        refused(() -> question(client.id(), 7L, 32, true, null, true), "chk_tg_account_token_question");
        refused(() -> question(client.id(), 7L, 31, true, null, false), "chk_tg_account_token_question");

        question(client.id(), 7L, 32, true, null, false);
        refused(() -> question(other.id(), 7L, 32, true, null, false), "ux_tg_account_question_chat");
        refused(() -> question(client.id(), 8L, 32, true, null, false), "ux_tg_account_question_user");
        question(other.id(), 8L, 32, true, null, false);
    }

    private static void refused(org.assertj.core.api.ThrowableAssert.ThrowingCallable insert, String constraint) {
        assertThatThrownBy(insert).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(constraint);
    }

    @Test
    @DisplayName("the chat index covers every claimed token, finished ones included (/stop needs them)")
    void should_indexFinishedTokensByChat_when_migrated() {
        String definition = jdbcTemplate.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE indexname = 'idx_tg_account_tokens_chat'", String.class);

        assertThat(definition).contains("claimed_chat_id IS NOT NULL").doesNotContain("finished_at");
    }

    @Test
    @DisplayName("the new outbox types and feed type are admitted and all feed CHECKs are validated")
    void should_admitNewTypes_when_migrated() {
        for (String type : new String[] {"INAPP_TELEGRAM", "TELEGRAM_LINKED_EMAIL"}) {
            jdbcTemplate.update("INSERT INTO notification_outbox (id, event_type, aggregate_id, status, attempts, "
                    + "created_at, updated_at) VALUES (?, ?, ?, 'SENT', 0, NOW(), NOW())",
                    UUID.randomUUID(), type, UUID.randomUUID());
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM pg_constraint WHERE convalidated "
                + "AND conname IN ('in_app_notification_type_chk', 'in_app_notification_shape_chk', "
                + "'in_app_notification_dedup_key_chk', 'in_app_notification_masked_contact_chk') "
                + "AND pg_get_constraintdef(oid) LIKE '%SECURITY_%'", Integer.class)).isGreaterThanOrEqualTo(3);
        assertThat(jdbcTemplate.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint "
                + "WHERE conname = 'in_app_notification_type_chk'", String.class))
                .contains("SECURITY_TELEGRAM_LINKED");
    }
}
