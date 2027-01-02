package com.beautica.notification.telegram.account;

import com.beautica.notification.telegram.link.ClaimResult;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@DisplayName("Telegram account link — renew, replace, move, token lifetime, cap and purge (phase 772)")
class TelegramAccountLinkIT extends AbstractTelegramAccountIT {

    private static final long CHAT = 7_720_000_001L;
    private static final long OTHER_CHAT = 7_720_000_002L;

    @Autowired private TelegramAccountRetentionService retention;
    @Autowired private AccountBookingDetailsSender sender;
    @Autowired private TelegramAccountWaitingShare waitingShare;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transactions;

    @Test
    @DisplayName("a new proof from the same chat renews the link and names no replaced chat")
    void should_renewSilently_when_sameChatProvesAgain() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);

        AccountProof again = connect(client, booking, CHAT);

        assertThat(again.replacedChatId()).isNull();
        assertThat(data.links(client.id())).isEqualTo(1);
        assertThat(sendRules.works(client.id())).isTrue();
    }

    @Test
    @DisplayName("another chat replaces the link and reports the old chat")
    void should_replaceAndReportOldChat_when_otherChatProves() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);

        AccountProof moved = connect(client, booking, OTHER_CHAT);

        assertThat(moved.replacedChatId()).isEqualTo(CHAT);
        assertThat(data.chatOf(client.id())).isEqualTo(OTHER_CHAT);
    }

    @Test
    @DisplayName("a chat linked to another account loses that link")
    void should_dropTheOtherAccountsLink_when_itsChatProvesASecondAccount() {
        var first = data.client();
        var second = data.client();
        connect(first, data.booking(first), CHAT);

        connect(second, data.booking(second), CHAT);

        assertThat(data.links(first.id())).isZero();
        assertThat(data.chatOf(second.id())).isEqualTo(CHAT);
    }

    @Test
    @DisplayName("a contact with another number connects nothing and burns the token")
    void should_refuseAndDeleteToken_when_numberDiffers() {
        var client = data.client();
        var stranger = data.client();
        String raw = issueRaw(data.booking(client));
        accountLinks.claim(raw, CHAT);

        assertThat(share(stranger, CHAT).result()).isEqualTo(AccountProof.Result.MISMATCH);

        assertThat(data.links(client.id())).isZero();
        assertThat(accountLinks.claim(raw, CHAT).result()).isEqualTo(ClaimResult.INVALID);
    }

    @Test
    @DisplayName("a token lives 30 minutes: claimable one second before, not one second after")
    void should_expireAfterThirtyMinutes_when_clockMoves() {
        var client = data.client();
        Instant issuedAt = Instant.now();
        clock.set(issuedAt);
        String early = issueRaw(data.booking(client));
        String late = issueRaw(data.booking(client));

        clock.set(issuedAt.plus(Duration.ofMinutes(30)).minusSeconds(1));
        assertThat(accountLinks.claim(early, CHAT).result()).isEqualTo(ClaimResult.CLAIMED);
        clock.set(issuedAt.plus(Duration.ofMinutes(30)).plusSeconds(1));
        assertThat(accountLinks.claim(late, OTHER_CHAT).result()).isEqualTo(ClaimResult.INVALID);
        assertThat(share(client, CHAT).result()).isEqualTo(AccountProof.Result.INVALID);
    }

    @Test
    @DisplayName("the sixth live token pushes out the oldest unclaimed one, never the claimed one")
    void should_keepFiveAndTheClaimedOne_when_sixthIssued() {
        var client = data.client();
        var booking = data.booking(client);
        String claimed = issueRaw(booking);
        accountLinks.claim(claimed, CHAT);
        clock.advance(Duration.ofSeconds(1));
        String oldestUnclaimed = issueRaw(booking);
        for (int i = 0; i < 4; i++) {
            clock.advance(Duration.ofSeconds(1));
            issueRaw(booking);
        }

        assertThat(data.tokens(client.id())).isEqualTo(5);
        assertThat(accountLinks.claim(oldestUnclaimed, OTHER_CHAT).result()).isEqualTo(ClaimResult.INVALID);
        assertThat(share(client, CHAT).result()).isEqualTo(AccountProof.Result.LINKED);
    }

    @Test
    @DisplayName("purge: tokens one day after expiry, BLOCKED links after twelve months")
    void should_purgeExpiredTokensAndOldBlockedLinks_when_run() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);
        accountLinks.markBlocked(CHAT);
        assertThat(sendRules.works(client.id())).isFalse();
        Instant now = Instant.now();

        assertThat(retention.purgeExpiredTokens(now, 100, 5)).isZero();
        assertThat(retention.purgeExpiredTokens(now.plus(Duration.ofDays(2)), 100, 5)).isEqualTo(1);
        assertThat(retention.purgeBlockedLinks(now, 100, 5)).isZero();
        assertThat(retention.purgeBlockedLinks(now.plus(Duration.ofDays(367)), 100, 5)).isEqualTo(1);
    }

    @Test
    @DisplayName("blocking deletes only the chat's waiting token; the link stays blocked until a new share")
    void should_stayBlocked_when_botKickedUntilNewShare() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);
        String unclaimed = issueRaw(booking);
        accountLinks.claim(issueRaw(booking), CHAT);
        assertThat(waitingTokens(client.id())).isEqualTo(1);

        accountLinks.markBlocked(CHAT);

        assertThat(waitingTokens(client.id())).isZero();
        assertThat(data.count("SELECT count(*) FROM telegram_account_link_tokens WHERE user_id = ? "
                + "AND claimed_chat_id IS NULL", client.id())).isEqualTo(1);
        assertThat(sendRules.works(client.id())).isFalse();
        Instant linked = linkedAt(client.id());
        int notices = securityNotices(client.id());
        assertThat(accountLinks.claim(unclaimed, CHAT).result()).isEqualTo(ClaimResult.CLAIMED);
        assertThat(share(client, CHAT).result()).isEqualTo(AccountProof.Result.LINKED);
        assertThat(sendRules.works(client.id())).isTrue();
        assertThat(linkedAt(client.id())).isEqualTo(linked);
        assertThat(securityNotices(client.id())).isEqualTo(notices).isEqualTo(1);
    }

    private int securityNotices(UUID userId) {
        return data.count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                + "AND type = 'SECURITY_TELEGRAM_LINKED'", userId);
    }

    /** A bot question of slice 2c, made by SQL: claimed by the chat, never finished. */
    private void question(UUID userId, long chat) {
        byte[] hash = new byte[32];
        new java.util.Random().nextBytes(hash);
        jdbcTemplate.update("INSERT INTO telegram_account_link_tokens (token_hash, user_id, expires_at, "
                + "claimed_chat_id, claimed_at, created_at, question_phone_hash, question_phone_proved_at) "
                + "VALUES (?, ?, NOW() + interval '7 days', ?, NOW() + interval '1 hour', NOW() - interval '1 day', "
                + "?, NOW())", hash, userId, chat, new byte[32]);
    }

    private int questions(UUID userId) {
        return data.count("SELECT count(*) FROM telegram_account_link_tokens WHERE user_id = ? "
                + "AND question_phone_hash IS NOT NULL", userId);
    }

    @Test
    @DisplayName("an open question is no share: a contact share and a release ignore it")
    void should_ignoreQuestion_when_sharedOrReleased() {
        var client = data.client();
        var other = data.client();
        question(client.id(), CHAT);

        assertThat(accountLinks.proveContact(CHAT, client.contact(), CHAT, CHAT)).isEmpty();
        assertThat(accountLinks.claim(issueRaw(data.booking(other)), CHAT).result()).isEqualTo(ClaimResult.CLAIMED);
        assertThat(questions(client.id())).as("a Start keeps the question").isEqualTo(1);
        transactions.executeWithoutResult(status -> waitingShare.releaseForChat(CHAT));
        assertThat(questions(client.id())).as("a release keeps the question").isEqualTo(1);
        assertThat(accountLinks.claim(issueRaw(data.booking(other)), CHAT).result()).isEqualTo(ClaimResult.CLAIMED);
        assertThat(share(other, CHAT).result()).isEqualTo(AccountProof.Result.LINKED);
        assertThat(questions(client.id())).as("ruling 27: the new link of this chat deletes it").isZero();
    }

    @Test
    @DisplayName("an open question is not one of the five live tokens of a place")
    void should_notCountQuestion_when_fiveSettingsTokensExist() {
        var client = data.client();
        question(client.id(), CHAT);

        for (int i = 0; i < 6; i++) {
            clock.advance(Duration.ofSeconds(1));
            accountLinks.issueForSettings(client.id()).orElseThrow();
        }

        assertThat(questions(client.id())).isEqualTo(1);
        assertThat(data.tokens(client.id())).isEqualTo(6);
    }

    @ParameterizedTest(name = "by /stop: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("a block and /stop delete the open question")
    void should_deleteQuestion_when_blockedOrStopped(boolean stop) {
        var client = data.client();
        question(client.id(), CHAT);

        if (stop) {
            accountLinks.stopChat(CHAT);
        } else {
            accountLinks.markBlocked(CHAT);
        }

        assertThat(questions(client.id())).isZero();
    }

    @ParameterizedTest(name = "blocked by 403: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("blocking chat A while chat B waits keeps B's token: B's share links")
    void should_linkChatB_when_chatABlockedWhileBWaits(boolean by403) {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);
        assertThat(accountLinks.claim(issueRaw(booking), OTHER_CHAT).result()).isEqualTo(ClaimResult.CLAIMED);

        if (by403) {
            accountLinks.markBlocked(client.id(), CHAT);
        } else {
            accountLinks.markBlocked(CHAT);
        }

        assertThat(share(client, OTHER_CHAT).result()).isEqualTo(AccountProof.Result.LINKED);
        assertThat(data.chatOf(client.id())).isEqualTo(OTHER_CHAT);
        assertThat(sendRules.works(client.id())).isTrue();
    }

    private int waitingTokens(UUID userId) {
        return data.count("SELECT count(*) FROM telegram_account_link_tokens WHERE user_id = ? "
                + "AND claimed_chat_id IS NOT NULL AND finished_at IS NULL", userId);
    }

    @Test
    @DisplayName("D9: the confirmation is sent to the proven chat, and not once the link is gone")
    void should_sendConfirmationOnlyWhileLinked_when_scheduled() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);

        sender.sendConfirmation(client.id(), CHAT, booking.bookingId());
        verify(telegram).sendWaiting(org.mockito.ArgumentMatchers.eq(CHAT), org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.clearInvocations(telegram);

        accountLinks.stopChat(CHAT);
        sender.sendConfirmation(client.id(), CHAT, booking.bookingId());
        sender.sendConfirmation(UUID.randomUUID(), CHAT, booking.bookingId());
        verifyNoInteractions(telegram);
    }

    private Instant linkedAt(UUID userId) {
        return jdbcTemplate.queryForObject("SELECT linked_at FROM telegram_account_links WHERE user_id = ?",
                java.sql.Timestamp.class, userId).toInstant();
    }

    @ParameterizedTest(name = "from BLOCKED: {0}")
    @ValueSource(booleans = {false, true})
    @DisplayName("D18: a new proof with the same chat and phone keeps linked_at")
    void should_keepLinkedAt_when_sameChatAndPhoneProveAgain(boolean blocked) {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);
        Instant first = linkedAt(client.id());
        if (blocked) {
            accountLinks.markBlocked(CHAT);
        }
        clock.advance(Duration.ofMinutes(5));

        connect(client, booking, CHAT);

        assertThat(linkedAt(client.id())).isEqualTo(first);
        assertThat(sendRules.works(client.id())).isTrue();
    }

    @Test
    @DisplayName("D18: another chat moves linked_at")
    void should_moveLinkedAt_when_otherChatProves() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);
        Instant first = linkedAt(client.id());
        clock.advance(Duration.ofMinutes(5));

        connect(client, booking, OTHER_CHAT);

        assertThat(linkedAt(client.id())).isAfter(first);
    }

    @Test
    @DisplayName("D18: a different stored phone hash moves linked_at even in the same chat")
    void should_moveLinkedAt_when_storedPhoneHashDiffers() {
        var client = data.client();
        var booking = data.booking(client);
        connect(client, booking, CHAT);
        Instant first = linkedAt(client.id());
        jdbcTemplate.update("UPDATE telegram_account_links SET phone_hash = decode(repeat('00', 32), 'hex') "
                + "WHERE user_id = ?", client.id());
        clock.advance(Duration.ofMinutes(5));

        connect(client, booking, CHAT);

        assertThat(linkedAt(client.id())).isAfter(first);
    }
}
