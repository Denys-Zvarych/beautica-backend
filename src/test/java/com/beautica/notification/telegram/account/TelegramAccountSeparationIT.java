package com.beautica.notification.telegram.account;

import com.beautica.common.security.PhoneHasher;
import com.beautica.notification.inapp.entity.InAppNotificationType;
import com.beautica.notification.inapp.service.InAppNotificationService;
import com.beautica.notification.telegram.link.TelegramLinkOrphanBackstop;
import com.beautica.notification.telegram.link.TelegramLinkRetentionService;
import com.beautica.notification.telegram.link.TelegramLinkService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("Telegram account link — guest-side removals never touch it (phase 772)")
class TelegramAccountSeparationIT extends AbstractTelegramAccountIT {

    private static final long CHAT = 7_722_000_001L;

    @Autowired private TelegramLinkService guestLinks;
    @Autowired private TelegramLinkOrphanBackstop backstop;
    @Autowired private TelegramLinkRetentionService guestRetention;
    @Autowired private PhoneHasher phoneHasher;
    @Autowired private InAppNotificationService notifications;
    @Autowired private TransactionTemplate transactions;

    private void guestLink(String phone, long chat) {
        jdbcTemplate.update("INSERT INTO telegram_links (id, phone_hash, chat_id, status, linked_at, status_changed_at) "
                        + "VALUES (?, ?, ?, 'ACTIVE', NOW() - interval '30 days', NOW() - interval '30 days')",
                UUID.randomUUID(), phoneHasher.hash(phone).hash(), chat);
    }

    @Test
    @DisplayName("guest unlink, guest phone erase and the orphan job leave the account link in place")
    void should_keepAccountLink_when_guestLinkRemoved() {
        var client = data.client();
        connect(client, data.booking(client), CHAT);
        guestLink(client.phone(), CHAT);

        guestLinks.unlinkPhone(client.phone());
        guestLink(client.phone(), CHAT);
        transactions.executeWithoutResult(status -> guestRetention.eraseForPhone(client.phone()));
        guestLink(client.phone(), CHAT);
        backstop.deleteOrphanLinks(Instant.now());

        assertThat(data.links(client.id())).isEqualTo(1);
        assertThat(sendRules.works(client.id())).isTrue();
    }

    @Test
    @DisplayName("a person with both links gets one message per booking event, through the account only")
    void should_enqueueOneMessagePerBooking_when_guestAndAccountLinksExist() {
        var client = data.client();
        connect(client, data.booking(client), CHAT);
        guestLink(client.phone(), CHAT);
        var booking = data.booking(client);
        jdbcTemplate.update("DELETE FROM notification_outbox");

        transactions.executeWithoutResult(status -> notifications.notifyClientOnlyBulk(
                InAppNotificationType.BOOKING_CANCELLED_SALON_CLOSED, java.util.List.of(booking.bookingId()), null));

        assertThat(jdbcTemplate.queryForList("SELECT event_type FROM notification_outbox", String.class))
                .containsExactly("INAPP_TELEGRAM");
    }
}
