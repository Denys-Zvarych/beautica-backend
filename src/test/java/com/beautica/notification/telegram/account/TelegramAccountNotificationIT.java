package com.beautica.notification.telegram.account;

import com.beautica.booking.job.BookingReminderJob;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 772 — the CLIENT column of D16 through real transitions, booking-SMS gate off. */
@TestPropertySource(properties = "app.booking.reminder-2h.enabled=true")
@DisplayName("Telegram account — a client is told about each provider change once (phase 772)")
class TelegramAccountNotificationIT extends AbstractTelegramAccountFlowIT {

    private static final long CHAT = 7_725_000_001L;

    @Autowired private BookingReminderJob reminderJob;

    private void assertOne(String title) {
        assertThat(delivered()).singleElement().asString().startsWith(title + "\n");
    }

    @Test
    @DisplayName("staff booking, moved, declined: one message each")
    void should_sendOneMessageEach_when_salonBooksMovesAndDeclines() throws Exception {
        Rig rig = rig();
        var client = signedInClient();
        connected(client, CHAT);
        String owner = fixtures.tokenFor(rig.ownerEmail());

        UUID visit = staffBooking(rig, client, at(2, 12), rig.masterServiceId());
        var created = delivered();
        UUID item = itemOf(visit);
        assertThat(created).singleElement().asString()
                .startsWith("Вас записано\n")
                .endsWith("/bookings/" + item);

        call(HttpMethod.PATCH, "/appointments/" + visit + "/services/" + item + "/reschedule", owner,
                "{\"newStartsAt\":\"" + at(2, 15).toOffsetDateTime() + "\"}");
        assertOne("Ваш запис перенесено");

        call(HttpMethod.PATCH, "/appointments/" + visit + "/services/" + item + "/decline", owner, "{}");
        assertOne("Ваш запис скасовано");
    }

    @Test
    @DisplayName("a day off that declines the booking: one message")
    void should_sendOneMessage_when_dayOffDeclines() throws Exception {
        Rig rig = rig();
        var client = signedInClient();
        connected(client, CHAT);
        staffBooking(rig, client, at(2, 12), rig.masterServiceId());
        delivered();
        LocalDate day = at(2, 12).toLocalDate();

        call(HttpMethod.PUT, "/masters/" + rig.masterId() + "/overrides/" + day,
                fixtures.tokenFor(rig.ownerEmail()),
                "{\"date\":\"" + day + "\",\"kind\":\"DAY_OFF\",\"mode\":\"INTERVAL\",\"intervals\":[],"
                        + "\"cancelOverlapping\":true}");

        assertOne("Ваш запис скасовано");
    }

    @Test
    @DisplayName("salon closed: one message")
    void should_sendOneMessage_when_salonCloses() throws Exception {
        Rig rig = rig();
        var client = signedInClient();
        connected(client, CHAT);
        staffBooking(rig, client, at(2, 12), rig.masterServiceId());
        delivered();

        call(HttpMethod.DELETE, "/salons/" + rig.salonId(), fixtures.tokenFor(rig.ownerEmail()), "");

        assertOne("Салон закрито, запис скасовано");
    }

    @Test
    @DisplayName("master removed: one message")
    void should_sendOneMessage_when_masterRemoved() throws Exception {
        Rig rig = rig();
        var client = signedInClient();
        connected(client, CHAT);
        staffBooking(rig, client, at(2, 12), rig.masterServiceId());
        delivered();

        call(HttpMethod.DELETE, "/salons/" + rig.salonId() + "/masters/" + rig.masterId(),
                fixtures.tokenFor(rig.ownerEmail()), "");

        assertOne("Майстер більше не приймає, запис скасовано");
    }

    @Test
    @DisplayName("the client's own create, move and cancel in the app are silent")
    void should_sendNothing_when_clientActs() throws Exception {
        Rig rig = rig();
        var client = signedInClient();
        connected(client, CHAT);
        String token = clientToken(client);

        var response = call(HttpMethod.POST, "/bookings", token,
                "{\"masterId\":\"" + rig.masterId() + "\",\"masterServiceId\":\"" + rig.masterServiceId()
                        + "\",\"startsAt\":\"" + at(2, 12).toOffsetDateTime() + "\"}");
        UUID booking = UUID.fromString(
                objectMapper.readTree(response.getBody()).path("data").path("id").asText());
        assertThat(delivered()).as("create").isEmpty();
        call(HttpMethod.PATCH, "/bookings/" + booking + "/reschedule", token,
                "{\"newStartsAt\":\"" + at(2, 15).toOffsetDateTime() + "\"}");
        assertThat(delivered()).as("move").isEmpty();
        call(HttpMethod.PATCH, "/bookings/" + booking + "/cancel", token,
                "{\"cancellationReason\":\"CLIENT_CANCELLED\"}");
        assertThat(delivered()).as("cancel").isEmpty();
    }

    @Test
    @DisplayName("24 h and 2 h reminders each arrive once")
    void should_sendEachReminderOnce_when_sweepsRun() {
        Rig rig = rig();
        var client = signedInClient();
        // Noon Kyiv: outside the 2 h leg's quiet hours whenever the suite runs.
        Instant noon = at(0, 12).toInstant();
        clock.set(noon);
        connect(client, data.booking(client), CHAT);
        drainWorker.drain();
        org.mockito.Mockito.clearInvocations(telegram);
        appBooking(rig, client, noon.plus(Duration.ofHours(24)), noon.minus(Duration.ofDays(2)));

        reminderJob.sendReminders();
        pinFeedRows(noon);
        assertOne("Нагадування про візит");

        appBooking(rig, client, noon.plus(Duration.ofMinutes(110)), noon.minus(Duration.ofDays(1)));
        reminderJob.sweepTwoHour();
        pinFeedRows(noon);
        assertOne("Нагадування про візит");
    }
}
