package com.beautica.notification.telegram.account;

import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.TimeZones;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import com.beautica.notification.sms.SmsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Phase 772 — real HTTP transitions, real outbox drain; only the Bot API and the SMS provider are mocks. Push is off
 * (test default) and the client has no device.
 */
abstract class AbstractTelegramAccountFlowIT extends AbstractTelegramAccountIT {

    @Autowired protected TestRestTemplate restTemplate;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired protected NotificationOutboxDrainWorker drainWorker;
    @MockitoBean protected SmsService sms;

    protected BookingTestFixtures fixtures;

    /** A named salon with one invited master and one service. */
    protected record Rig(UUID salonId, String ownerEmail, UUID masterId, UUID masterServiceId) {
    }

    @BeforeEach
    void setUpFixtures() {
        fixtures = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
    }

    @AfterEach
    void noSmsEver() {
        verifyNoInteractions(sms);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM notification_outbox WHERE event_type = 'INAPP_PUSH'", Integer.class)).isZero();
    }

    protected Rig rig() {
        var salon = fixtures.createSalon("tg772-owner-" + UUID.randomUUID() + "@beautica.test");
        jdbcTemplate.update("UPDATE salons SET name = 'Оазис' WHERE id = ?", salon.salonId());
        UUID masterServiceId = fixtures.createSalonService(salon.salonId(), salon.masterId());
        fixtures.addWorkingHoursForEveryDay(salon.masterId());
        jdbcTemplate.update("UPDATE users SET first_name = 'Марія', last_name = 'Левченко' "
                + "WHERE id = (SELECT user_id FROM masters WHERE id = ?)", salon.masterId());
        return new Rig(salon.salonId(), salon.ownerEmail(), salon.masterId(), masterServiceId);
    }

    /** A registered client who can sign in. */
    protected TelegramAccountTestSupport.Client signedInClient() {
        var client = data.client();
        String email = "tg772-c-" + UUID.randomUUID() + "@beautica.test";
        UUID helper = fixtures.createUser(email, "CLIENT", null);
        jdbcTemplate.update("UPDATE users SET password_hash = (SELECT password_hash FROM users WHERE id = ?), "
                + "email_verified = true WHERE id = ?", helper, client.id());
        return client;
    }

    protected String clientToken(TelegramAccountTestSupport.Client client) throws Exception {
        return fixtures.tokenFor(jdbcTemplate.queryForObject(
                "SELECT email FROM users WHERE id = ?", String.class, client.id()));
    }

    protected ResponseEntity<String> call(HttpMethod method, String path, String token, String body) {
        ResponseEntity<String> response = restTemplate.exchange("/api/v1" + path, method,
                new HttpEntity<>(body, fixtures.bearerHeaders(token)), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful())
                .as("%s %s -> %s %s", method, path, response.getStatusCode(), response.getBody()).isTrue();
        return response;
    }

    /** Tomorrow (or later) at {@code hour}:00 Kyiv, inside the seeded working hours. */
    protected ZonedDateTime at(int daysAhead, int hour) {
        return LocalDate.now(TimeZones.KYIV).plusDays(daysAhead).atTime(hour, 0).atZone(TimeZones.KYIV);
    }

    /** A booking the salon adds for the client's phone; returns the visit id. */
    protected UUID staffBooking(Rig rig, TelegramAccountTestSupport.Client client, ZonedDateTime startsAt,
                                UUID... masterServiceIds) throws Exception {
        String services = java.util.Arrays.stream(masterServiceIds).map(id -> "\"" + id + "\"")
                .collect(java.util.stream.Collectors.joining(","));
        String body = "{\"masterServiceIds\":[" + services + "],\"startsAt\":\"" + startsAt.toOffsetDateTime()
                + "\",\"guest\":{\"name\":\"Ірина\",\"surname\":\"Тестова\",\"phone\":\"" + client.phone() + "\"}}";
        var response = call(HttpMethod.POST, "/masters/" + rig.masterId() + "/bookings",
                fixtures.tokenFor(rig.ownerEmail()), body);
        return UUID.fromString(objectMapper.readTree(response.getBody()).path("data").path("id").asText());
    }

    protected UUID itemOf(UUID appointmentId) {
        return jdbcTemplate.queryForObject("SELECT id FROM bookings WHERE appointment_id = ? LIMIT 1", UUID.class,
                appointmentId);
    }

    /** Drains the outbox and returns what Telegram got since the last call. */
    protected List<String> delivered() {
        drainWorker.drain();
        ArgumentCaptor<String> texts = ArgumentCaptor.forClass(String.class);
        boolean any = mockingDetails(telegram).getInvocations().stream()
                .anyMatch(i -> i.getMethod().getName().equals("sendWaiting"));
        if (!any) {
            return List.of();
        }
        org.mockito.Mockito.verify(telegram, org.mockito.Mockito.atLeastOnce())
                .sendWaiting(anyLong(), texts.capture());
        List<String> result = List.copyOf(texts.getAllValues());
        clearInvocations(telegram);
        return result;
    }

    /** Connects {@code client} to {@code chat} from the page of one of their link bookings. */
    protected void connected(TelegramAccountTestSupport.Client client, long chat) {
        clock.set(java.time.Instant.now());
        connect(client, data.booking(client), chat);
        drainWorker.drain();
        clearInvocations(telegram);
    }

    /** The rows were stamped by the database clock; the send rules compare them with the pinned one. */
    protected void pinFeedRows(Instant instant) {
        jdbcTemplate.update("UPDATE in_app_notification SET created_at = ? WHERE type = 'BOOKING_REMINDER'",
                OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
    }

    protected void appBooking(Rig rig, TelegramAccountTestSupport.Client client, Instant startsAt, Instant createdAt) {
        OffsetDateTime start = OffsetDateTime.ofInstant(startsAt, ZoneOffset.UTC);
        OffsetDateTime created = OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC);
        jdbcTemplate.update("INSERT INTO bookings (id, master_id, master_service_id, salon_id, client_id, status, "
                        + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                        + "buffer_minutes_at_booking, booking_source, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, ?, 'CONFIRMED', ?, ?, 500.00, 30, 0, 'APP', ?, ?)",
                UUID.randomUUID(), rig.masterId(), rig.masterServiceId(), rig.salonId(), client.id(), start,
                start.plusMinutes(30), created, created);
    }
}
