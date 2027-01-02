package com.beautica.notification.telegram.account;

import com.beautica.auth.Role;
import com.beautica.booking.job.BookingReminderJob;
import com.beautica.notification.inapp.push.PushCopy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;

/** Phase 772 — the columns of D16 through real transitions, booking-SMS gate off. */
@TestPropertySource(properties = {
        "app.booking.reminder-2h.enabled=true",
        "app.telegram.account.roles=CLIENT,INDEPENDENT_MASTER,SALON_MASTER,SALON_OWNER,SALON_ADMIN"})
@DisplayName("Telegram account — each side is told about a change of the other once (phase 772)")
class TelegramAccountNotificationIT extends AbstractTelegramAccountFlowIT {

    private static final long CHAT = 7_725_000_001L;

    @Autowired private BookingReminderJob reminderJob;
    @Autowired private com.beautica.common.security.PhoneHasher phoneHasher;
    @Autowired private com.beautica.notification.inapp.repository.InAppNotificationRepository feedRepository;
    @Autowired private com.beautica.notification.inapp.service.NotificationViewAssembler assembler;
    @Autowired private org.springframework.transaction.support.TransactionTemplate transactions;

    /** The page booking used to connect sits hours from now and would otherwise overlap an app booking. */
    private void freeTheCalendarOf(TelegramAccountTestSupport.Client client) {
        jdbcTemplate.update("UPDATE bookings SET status = 'CANCELLED' WHERE client_id = ?", client.id());
    }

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
        freeTheCalendarOf(client);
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

        staffBooking(rig, client, at(3, 12), rig.masterServiceId());
        assertThat(delivered()).as("positive control: the link does work").hasSize(1);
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

    private static final long OWNER_CHAT = 7_725_000_011L;
    private static final long MASTER_CHAT = 7_725_000_012L;
    private static final long ADMIN_CHAT = 7_725_000_013L;
    private static final String CLIENT_NAME = "Зореслава";
    private static final String CLIENT_SURNAME = "Унікаленко";
    private static final String NOTE = "Нотатка7Q9";
    private static final String DECLINE = "{\"cancellationReason\":\"PROVIDER_UNAVAILABLE\"}";
    private static final String MASTER_SUFFIX = " · майстер Марія Левченко";

    /** A salon whose owner, invited master and admin all have a linked chat. */
    private record Team(Rig rig, String ownerToken, String adminToken) {
    }

    private UUID ownerOf(UUID salonId) {
        return jdbcTemplate.queryForObject("SELECT owner_id FROM salons WHERE id = ?", UUID.class, salonId);
    }

    private UUID userOf(UUID masterId) {
        return jdbcTemplate.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
    }

    private void link(UUID userId, long chat) {
        String phone = "+38067" + String.format("%07d", chat % 10_000_000);
        jdbcTemplate.update("UPDATE users SET phone_number = ?, phone_verified_at = NOW() WHERE id = ?",
                phone, userId);
        jdbcTemplate.update("INSERT INTO telegram_account_links "
                        + "(user_id, phone_hash, chat_id, status, linked_at, status_changed_at) "
                        + "VALUES (?, ?, ?, 'ACTIVE', NOW() - interval '1 day', NOW())",
                userId, phoneHasher.hash(phone).hash(), chat);
    }

    private Team team() throws Exception {
        Rig rig = rig();
        jdbcTemplate.update("UPDATE service_definitions SET name = 'Манікюр' WHERE owner_id = ?", rig.salonId());
        String email = "tg772-admin-" + UUID.randomUUID() + "@beautica.test";
        UUID admin = fixtures.createUser(email, "SALON_ADMIN", rig.salonId());
        link(ownerOf(rig.salonId()), OWNER_CHAT);
        link(userOf(rig.masterId()), MASTER_CHAT);
        link(admin, ADMIN_CHAT);
        return new Team(rig, fixtures.tokenFor(rig.ownerEmail()), fixtures.tokenFor(email));
    }

    private TelegramAccountTestSupport.Client namedClient() {
        var client = signedInClient();
        jdbcTemplate.update("UPDATE users SET first_name = ?, last_name = ? WHERE id = ?",
                CLIENT_NAME, CLIENT_SURNAME, client.id());
        connected(client, CHAT);
        freeTheCalendarOf(client);
        return client;
    }

    private UUID bookInApp(Rig rig, String clientToken, ZonedDateTime startsAt) throws Exception {
        var response = call(HttpMethod.POST, "/bookings", clientToken,
                "{\"masterId\":\"" + rig.masterId() + "\",\"masterServiceId\":\"" + rig.masterServiceId()
                        + "\",\"startsAt\":\"" + startsAt.toOffsetDateTime()
                        + "\",\"clientComment\":\"" + NOTE + "\"}");
        return UUID.fromString(objectMapper.readTree(response.getBody()).path("data").path("id").asText());
    }

    /** Drains the outbox and returns what each chat got since the last call. */
    private Map<Long, List<String>> byChat() {
        drainWorker.drain();
        Map<Long, List<String>> sent = mockingDetails(telegram).getInvocations().stream()
                .filter(i -> i.getMethod().getName().equals("sendWaiting"))
                .collect(Collectors.groupingBy(i -> i.getArgument(0, Long.class),
                        Collectors.mapping(i -> i.getArgument(1, String.class), Collectors.toList())));
        clearInvocations(telegram);
        return sent;
    }

    private void assertOneEach(Map<Long, List<String>> sent, String title, Long... chats) {
        assertThat(sent).containsOnlyKeys(chats);
        sent.forEach((chat, texts) -> assertThat(texts).as("chat %s", chat)
                .singleElement().asString().startsWith(title + "\n"));
    }

    /** The push line of every unread provider feed row of one type, as the push dispatcher builds it. */
    private List<String> pushLines(String type) {
        return transactions.execute(status -> {
            List<UUID> ids = jdbcTemplate.queryForList(
                    "SELECT n.id FROM in_app_notification n JOIN users u ON u.id = n.recipient_user_id "
                            + "WHERE n.type = ? AND u.role <> 'CLIENT'", UUID.class, type);
            var rows = feedRepository.findAllForPushDispatch(ids);
            Map<UUID, Role> roles = rows.stream().map(row -> row.getRecipientUserId()).distinct()
                    .collect(Collectors.toMap(id -> id, id -> Role.valueOf(jdbcTemplate.queryForObject(
                            "SELECT role FROM users WHERE id = ?", String.class, id))));
            var views = assembler.assembleForRecipients(rows, roles);
            return rows.stream()
                    .map(row -> PushCopy.body(row.getType(), false, views.get(row.getId()).params()))
                    .toList();
        });
    }

    @Test
    @DisplayName("the client's own app booking: owner, master and admin get one each, without name, note, phone or link")
    void should_tellEachProviderOnceWithoutClient_when_clientBooksInApp() throws Exception {
        Team team = team();
        var client = namedClient();

        bookInApp(team.rig(), clientToken(client), at(2, 12));
        Map<Long, List<String>> sent = byChat();

        assertThat(pushLines("BOOKING_CREATED")).as("positive control: the push line names the client")
                .hasSize(3).allSatisfy(line -> assertThat(line).contains(CLIENT_NAME + " " + CLIENT_SURNAME));
        assertOneEach(sent, "Новий запис", OWNER_CHAT, MASTER_CHAT, ADMIN_CHAT);
        sent.values().forEach(texts -> assertThat(texts.get(0))
                .contains("Манікюр, ")
                .doesNotContain(CLIENT_NAME, CLIENT_SURNAME, NOTE, client.phone(), client.contact(), "http",
                        "/bookings/"));
        assertThat(sent.get(OWNER_CHAT).get(0)).endsWith(MASTER_SUFFIX);
        assertThat(sent.get(ADMIN_CHAT).get(0)).endsWith(MASTER_SUFFIX);
        assertThat(sent.get(MASTER_CHAT).get(0)).doesNotContain("майстер").endsWith(":00");
    }

    @Test
    @DisplayName("the client's own app booking: the independent master gets one, the client none")
    void should_tellIndependentMasterOnce_when_clientBooksInApp() throws Exception {
        String email = "tg772-indep-" + UUID.randomUUID() + "@beautica.test";
        UUID master = fixtures.createIndependentMaster(email);
        UUID service = fixtures.createIndependentMasterService(master, "Манікюр");
        fixtures.addWorkingHoursForEveryDay(master);
        link(userOf(master), MASTER_CHAT);
        var client = namedClient();

        bookInApp(new Rig(null, email, master, service), clientToken(client), at(2, 12));
        Map<Long, List<String>> sent = byChat();

        assertOneEach(sent, "Новий запис", MASTER_CHAT);
        assertThat(sent.get(MASTER_CHAT).get(0))
                .contains("Манікюр, ")
                .doesNotContain(CLIENT_NAME, CLIENT_SURNAME, NOTE, "майстер", "http");
    }

    @Test
    @DisplayName("the client moves and cancels: each provider is told once each time")
    void should_tellProviders_when_clientMovesAndCancels() throws Exception {
        Team team = team();
        String token = clientToken(namedClient());
        UUID booking = bookInApp(team.rig(), token, at(2, 12));
        byChat();

        call(HttpMethod.PATCH, "/bookings/" + booking + "/reschedule", token,
                "{\"newStartsAt\":\"" + at(2, 15).toOffsetDateTime() + "\"}");
        Map<Long, List<String>> moved = byChat();
        call(HttpMethod.PATCH, "/bookings/" + booking + "/cancel", token,
                "{\"cancellationReason\":\"CLIENT_CANCELLED\"}");
        Map<Long, List<String>> cancelled = byChat();

        assertOneEach(moved, "Запис перенесено", OWNER_CHAT, MASTER_CHAT, ADMIN_CHAT);
        assertThat(moved.get(ADMIN_CHAT).get(0)).contains("новий час: ").doesNotContain(CLIENT_NAME, "http");
        assertOneEach(cancelled, "Клієнт скасував запис", OWNER_CHAT, MASTER_CHAT, ADMIN_CHAT);
        assertThat(cancelled.get(OWNER_CHAT).get(0)).doesNotContain(CLIENT_NAME, "http");
    }

    @Test
    @DisplayName("a visit of two services reads « +1 »")
    void should_countExtraServices_when_clientBooksTwoInApp() throws Exception {
        Team team = team();
        var client = namedClient();
        UUID second = fixtures.createSalonService(team.rig().salonId(), team.rig().masterId());

        call(HttpMethod.POST, "/appointments", clientToken(client),
                "{\"masterId\":\"" + team.rig().masterId() + "\",\"masterServiceIds\":[\""
                        + team.rig().masterServiceId() + "\",\"" + second + "\"],\"startsAt\":\""
                        + at(2, 12).toOffsetDateTime() + "\"}");
        Map<Long, List<String>> sent = byChat();

        assertOneEach(sent, "Новий запис", OWNER_CHAT, MASTER_CHAT, ADMIN_CHAT);
        sent.values().forEach(texts -> assertThat(texts.get(0)).contains("Манікюр +1, ").doesNotContain("http"));
    }

    @Test
    @DisplayName("the admin moves and declines: the master is told, the admin and a non-performing owner are not")
    void should_tellOnlyPerformer_when_adminMovesAndDeclines() throws Exception {
        Team team = team();
        UUID booking = bookInApp(team.rig(), clientToken(namedClient()), at(2, 12));
        byChat();

        call(HttpMethod.PATCH, "/bookings/" + booking + "/reschedule", team.adminToken(),
                "{\"newStartsAt\":\"" + at(2, 15).toOffsetDateTime() + "\"}");
        Map<Long, List<String>> moved = byChat();
        call(HttpMethod.PATCH, "/bookings/" + booking + "/decline", team.adminToken(), DECLINE);
        Map<Long, List<String>> declined = byChat();

        assertThat(moved).containsOnlyKeys(MASTER_CHAT, CHAT);
        assertThat(moved.get(MASTER_CHAT)).singleElement().asString().startsWith("Запис перенесено\n")
                .doesNotContain(CLIENT_NAME, "http");
        assertThat(declined).containsOnlyKeys(MASTER_CHAT, CHAT);
        assertThat(declined.get(MASTER_CHAT)).singleElement().asString().startsWith("Запис скасовано\n")
                .doesNotContain(CLIENT_NAME, "http");
    }

    @Test
    @DisplayName("an owner who performs the service is told that the salon cancelled")
    void should_tellPerformingOwner_when_adminDeclines() throws Exception {
        Team team = team();
        UUID owner = ownerOf(team.rig().salonId());
        UUID ownerMaster = fixtures.createOwnerAsMaster(team.rig().salonId(), owner);
        UUID service = fixtures.createSalonService(team.rig().salonId(), ownerMaster);
        fixtures.addWorkingHoursForEveryDay(ownerMaster);
        Rig ownerRig = new Rig(team.rig().salonId(), team.rig().ownerEmail(), ownerMaster, service);
        UUID booking = bookInApp(ownerRig, clientToken(namedClient()), at(2, 12));
        byChat();

        call(HttpMethod.PATCH, "/bookings/" + booking + "/decline", team.adminToken(), DECLINE);

        Map<Long, List<String>> declined = byChat();
        assertThat(declined).containsOnlyKeys(OWNER_CHAT, CHAT);
        assertThat(declined.get(OWNER_CHAT)).singleElement().asString().startsWith("Запис скасовано\n");
    }

    @Test
    @DisplayName("a walk-in the admin adds reaches only the performing master")
    void should_tellOnlyPerformingMaster_when_adminAddsWalkIn() throws Exception {
        Team team = team();

        call(HttpMethod.POST, "/masters/" + team.rig().masterId() + "/bookings", team.adminToken(),
                "{\"masterServiceIds\":[\"" + team.rig().masterServiceId() + "\"],\"startsAt\":\""
                        + at(2, 12).toOffsetDateTime()
                        + "\",\"guest\":{\"name\":\"Зореслава\",\"surname\":\"Унікаленко\","
                        + "\"phone\":\"+380639876543\"}}");
        Map<Long, List<String>> sent = byChat();

        assertOneEach(sent, "Новий запис", MASTER_CHAT);
        assertThat(sent.get(MASTER_CHAT).get(0))
                .doesNotContain(CLIENT_NAME, CLIENT_SURNAME, "380639876543", "http");
    }

    @Test
    @DisplayName("a client without a name still arrives, and a hostile service name cannot plant a tappable entity")
    void should_arriveDefused_when_clientUnnamedAndServiceHostile() throws Exception {
        Team team = team();
        var client = signedInClient();
        jdbcTemplate.update("UPDATE users SET first_name = NULL, last_name = NULL WHERE id = ?", client.id());
        jdbcTemplate.update("UPDATE service_definitions SET name = '@evil_bot /stop #x' WHERE owner_id = ?",
                team.rig().salonId());

        bookInApp(team.rig(), clientToken(client), at(2, 12));
        Map<Long, List<String>> sent = byChat();

        assertOneEach(sent, "Новий запис", OWNER_CHAT, MASTER_CHAT, ADMIN_CHAT);
        assertThat(sent.get(MASTER_CHAT).get(0)).contains("@\u2060evil_bot /\u2060stop #\u2060x, ");
    }

    @Test
    @DisplayName("a client cancels one service by link: the independent master is told once")
    void should_tellIndependentMaster_when_oneServiceCancelledByLink() {
        var client = data.client();
        var visit = data.visit(client, 72, List.of("CONFIRMED", "CONFIRMED", "CONFIRMED"));
        UUID master = jdbcTemplate.queryForObject(
                "SELECT master_id FROM bookings WHERE id = ?", UUID.class, visit.bookingId());
        link(userOf(master), MASTER_CHAT);

        var response = restTemplate.postForEntity("/api/v1/book/cancel/" + visit.cancelToken(),
                new org.springframework.http.HttpEntity<>(
                        Map.of("bookingIds", List.of(visit.bookingIds().get(1)))), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(response.getBody()).isTrue();
        Map<Long, List<String>> sent = byChat();

        assertOneEach(sent, "Клієнт скасував запис", MASTER_CHAT);
        assertThat(sent.get(MASTER_CHAT).get(0)).doesNotContain("Ірина", "Тестова", "http");
    }

    @Test
    @DisplayName("an independent master: the client's move and cancel reach the master, the master's reach the client")
    void should_tellOnlyTheOtherSide_when_independentMasterOrClientMovesAndCancels() throws Exception {
        String email = "tg772-indep-" + UUID.randomUUID() + "@beautica.test";
        UUID master = fixtures.createIndependentMaster(email);
        UUID service = fixtures.createIndependentMasterService(master, "Манікюр");
        fixtures.addWorkingHoursForEveryDay(master);
        link(userOf(master), MASTER_CHAT);
        // The client's message names the master; without a name it is (rightly) never sent.
        fixtures.nameMaster(master);
        String token = clientToken(namedClient());
        Rig solo = new Rig(null, email, master, service);
        UUID first = bookInApp(solo, token, at(2, 12));
        UUID second = bookInApp(solo, token, at(3, 12));
        byChat();

        call(HttpMethod.PATCH, "/bookings/" + first + "/reschedule", token,
                "{\"newStartsAt\":\"" + at(2, 15).toOffsetDateTime() + "\"}");
        assertOneEach(byChat(), "Запис перенесено", MASTER_CHAT);
        call(HttpMethod.PATCH, "/bookings/" + first + "/cancel", token,
                "{\"cancellationReason\":\"CLIENT_CANCELLED\"}");
        assertOneEach(byChat(), "Клієнт скасував запис", MASTER_CHAT);

        String masterToken = fixtures.tokenFor(email);
        call(HttpMethod.PATCH, "/bookings/" + second + "/reschedule", masterToken,
                "{\"newStartsAt\":\"" + at(3, 15).toOffsetDateTime() + "\"}");
        assertOneEach(byChat(), "Ваш запис перенесено", CHAT);
        call(HttpMethod.PATCH, "/bookings/" + second + "/decline", masterToken, DECLINE);
        assertOneEach(byChat(), "Ваш запис скасовано", CHAT);
    }

    @Test
    @DisplayName("an admin rotated to another salon with a message still queued gets nothing; the others do")
    void should_skipTheAdmin_when_rotatedAwayBeforeTheSend() throws Exception {
        Team team = team();
        UUID other = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO salons (id, owner_id, name, is_active, created_at, updated_at, city_id) "
                + "SELECT ?, owner_id, 'Друга', true, NOW(), NOW(), city_id FROM salons WHERE id = ?",
                other, team.rig().salonId());
        UUID admin = jdbcTemplate.queryForObject(
                "SELECT user_id FROM telegram_account_links WHERE chat_id = ?", UUID.class, ADMIN_CHAT);
        bookInApp(team.rig(), clientToken(namedClient()), at(2, 12));

        call(HttpMethod.PATCH, "/salons/" + team.rig().salonId() + "/admins/" + admin + "/salon",
                fixtures.tokenFor(team.rig().ownerEmail()), "{\"destinationSalonId\":\"" + other + "\"}");
        Map<Long, List<String>> sent = byChat();

        assertOneEach(sent, "Новий запис", OWNER_CHAT, MASTER_CHAT);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM telegram_account_links WHERE user_id = ?", Integer.class, admin))
                .as("the link itself stays: only the access rule stops the message").isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"admins", "masters"})
    @DisplayName("removed through the API with a message still queued: link gone, nothing to that chat")
    void should_sendNothingToRemovedStaff_when_removedThroughApi(String kind) throws Exception {
        Team team = team();
        boolean admin = kind.equals("admins");
        long removedChat = admin ? ADMIN_CHAT : MASTER_CHAT;
        UUID removedUser = jdbcTemplate.queryForObject(
                "SELECT user_id FROM telegram_account_links WHERE chat_id = ?", UUID.class, removedChat);
        bookInApp(team.rig(), clientToken(namedClient()), at(2, 12));
        UUID target = admin ? removedUser : team.rig().masterId();

        call(HttpMethod.DELETE, "/salons/" + team.rig().salonId() + "/" + kind + "/" + target,
                team.ownerToken(), "");
        Map<Long, List<String>> sent = byChat();

        assertThat(sent).containsKey(OWNER_CHAT).doesNotContainKey(removedChat);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM telegram_account_links WHERE user_id = ?", Integer.class, removedUser))
                .isZero();
    }
}
