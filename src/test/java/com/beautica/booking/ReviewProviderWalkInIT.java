package com.beautica.booking;

import com.beautica.client.service.ClientPhoneAttachService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * B589 (CLI-103, GST-89, D4) — a review provider's walk-in phone is never trusted: no attach to a real account that
 * owns the number (create-time or retroactive), no SMS / Telegram. SMS gate ON, so a missing wall is visible on the wire.
 */
@TestPropertySource(properties = "app.booking.sms.enabled=true")
@DisplayName("B589 — review provider walk-in: no attach, no SMS")
class ReviewProviderWalkInIT extends AbstractWalkInBookingSmsIT {

    @Autowired private ClientPhoneAttachService attachService;

    @Test
    @DisplayName("review master walk-in with a real client's verified phone: stays a guest, no SMS, the client's list is unchanged")
    void should_keepGuestAndSendNoSms_when_reviewMasterWalksInWithARealClientsPhone() {
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = ?", salon.ownerId());
        UUID clientId = realClientWithVerifiedPhone();

        var resp = createWalkIn(tomorrowAtNoon());

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        Map<String, Object> booking = onlyBooking();
        assertThat(booking.get("client_id")).isNull();
        assertThat(booking.get("guest_phone")).isEqualTo(E164_PHONE);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM bookings WHERE client_id = ?", Integer.class, clientId)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notification_outbox", Integer.class)).isZero();
        TURBOSMS.verify(0, postRequestedFor(urlEqualTo(TURBOSMS_PATH)));
    }

    @Test
    @DisplayName("review salon guest (LINK) booking: refused as the unknown-master 404 (GST-90) — no booking, no SMS, no outbox row")
    void should_refuseAndSendNoSms_when_guestBooksAReviewProvider() {
        // B590 (GST-90): a guest create on a review provider's link is refused up front, so nothing can reach the typed phone.
        // (The earlier 201-then-no-SMS shape is unreachable; the legacy cross-wall row is covered in SalonGuestBookingSmsIT.)
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = ?", salon.ownerId());
        resetTurbosms();

        var resp = createGuestBooking(tomorrowAtNoon());

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM bookings", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM notification_outbox", Integer.class)).isZero();
        TURBOSMS.verify(0, postRequestedFor(urlEqualTo(TURBOSMS_PATH)));
    }

    @Test
    @DisplayName("real provider walk-in with a FLAGGED account's verified phone: not attached, the SMS goes out as for a guest")
    void should_notAttachAndStillSendSms_when_phoneBelongsToAFlaggedAccount() {
        UUID flaggedClient = realClientWithVerifiedPhone();
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = ?", flaggedClient);

        var resp = createWalkIn(tomorrowAtNoon());

        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(onlyBooking().get("client_id")).isNull();
        TURBOSMS.verify(1, postRequestedFor(urlEqualTo(TURBOSMS_PATH)));
    }

    @Test
    @DisplayName("retroactive attach: a verified phone attaches a real provider's walk-in but never a review provider's")
    void should_attachOnlyTheRealProvidersRow_when_thePhoneIsVerifiedLater() {
        Salon realSalon = seedSalon();
        jdbcTemplate.update("UPDATE users SET is_review_account = true WHERE id = ?", salon.ownerId());
        String reviewToken = tokenFor(salon.ownerEmail());
        String realToken = tokenFor(realSalon.ownerEmail());
        Visit reviewVisit = postWalkIn(salon.masterId(), List.of(salon.masterServiceId()), reviewToken, tomorrowAtNoon());
        Visit realVisit = postWalkIn(realSalon.masterId(), List.of(realSalon.masterServiceId()), realToken, tomorrowAtNoon());
        UUID clientId = realClientWithVerifiedPhone();

        attachService.sweep(10);

        assertThat(clientOf(reviewVisit.booking(0))).as("review provider's booking never attaches").isNull();
        assertThat(clientOf(realVisit.booking(0))).as("real provider's booking attaches (control)").isEqualTo(clientId);
    }

    private UUID clientOf(UUID bookingId) {
        return jdbcTemplate.queryForObject("SELECT client_id FROM bookings WHERE id = ?", UUID.class, bookingId);
    }
}
