package com.beautica.notification.telegram.webhook;

import com.beautica.auth.PhoneRegistrationService;
import com.beautica.auth.Role;
import com.beautica.auth.dto.RegisterRequest;
import com.beautica.auth.dto.SelfRegistrationRole;
import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.SocialProviderGate;
import com.beautica.auth.social.support.AbstractSocialAuthIT;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.booking.domain.CancelTokenHasher;
import com.beautica.booking.domain.GuestCancelToken;
import com.beautica.booking.service.GuestCancelUrlBuilder;
import com.beautica.common.security.PhoneHasher;
import com.beautica.config.TelegramAccountProperties;
import com.beautica.config.TelegramProperties;
import com.beautica.notification.channel.GuestMessageKind;
import com.beautica.notification.channel.GuestMessageRouter;
import com.beautica.notification.sms.SmsService;
import com.beautica.notification.service.NotificationOutboxDrainWorker;
import com.beautica.notification.telegram.TelegramDeliveryException;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.TelegramRecipientGoneException;
import com.beautica.notification.telegram.account.TelegramAccountLinkService;
import com.beautica.notification.telegram.account.TelegramAccountRetentionService;
import com.beautica.notification.telegram.account.TelegramAccountTestSupport;
import com.beautica.notification.telegram.account.TelegramGuestToAccountOffer;
import com.beautica.notification.telegram.link.TelegramLinkService;
import com.beautica.notification.telegram.link.TelegramLinkTestSupport;
import com.beautica.user.ClientAccountDeletionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.TaskExecutor;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Phase 772 (D25) — a guest with Telegram who becomes a client: asked once in the bot, linked only by the tap. Real
 * registration paths, webhook and Postgres; the Bot API is a mock. Every "not asked" case changes ONE condition of the
 * fixture that {@link NotAsked#should_ask_when_fixtureUntouched} shows to ask.
 */
@TestPropertySource(properties = {
        TelegramLinkTestSupport.BOT_USERNAME_PROPERTY,
        TelegramWebhookTestSupport.ENABLED_PROPERTY,
        TelegramWebhookTestSupport.CAPTURE_MODE_PROPERTY,
        TelegramWebhookTestSupport.SECRET_PROPERTY,
        TelegramAccountTestSupport.ROLES_PROPERTY,
        "app.telegram.account.question=true",
        // Guest messages reach the chat (and mark their page) only with the booking SMS gate open.
        "app.booking.sms.enabled=true"})
@DisplayName("Telegram account — the bot question after registration (phase 772 D25)")
class TelegramGuestToAccountIT extends AbstractSocialAuthIT {

    private static final AtomicLong CHATS = new AtomicLong(7_727_000_000L);
    private static final String CONFIRM = "Так, надсилати";
    private static final String UNSUBSCRIBE = "Відписатися від Telegram";
    private static final List<String> BUTTONS = List.of(CONFIRM, UNSUBSCRIBE);
    private static final String QUESTION = "У вас тепер є акаунт Beautica з цим номером. Надсилати сюди всі "
            + "сповіщення про записи вашого акаунта: і за посиланням, і зроблені в застосунку чи салоном? Це "
            + "безкоштовно, у застосунку вони теж залишаться. Вимкнути можна будь-коли: /stop. Політика: "
            + "beautica.app/privacy";

    @Autowired private PhoneHasher phoneHasher;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private TransactionTemplate transactions;
    @Autowired private TelegramGuestToAccountOffer offer;
    @Autowired private TelegramAccountLinkService accountLinks;
    @Autowired private TelegramLinkService guestLinks;
    @Autowired private TelegramAccountRetentionService retention;
    @Autowired private PhoneRegistrationService phoneRegistration;
    @Autowired private ClientAccountDeletionService accountDeletion;
    @Autowired private NotificationOutboxDrainWorker drainWorker;
    @MockitoBean private TelegramMessenger telegram;
    /** The guest SMS leg (the gate is open, no real provider). */
    @MockitoBean private SmsService sms;
    @Autowired private GuestMessageRouter router;
    @Autowired private GuestCancelUrlBuilder cancelUrls;
    @MockitoSpyBean(name = "telegramDetailsExecutor") private TaskExecutor detailsExecutor;
    @MockitoSpyBean private TelegramAccountProperties accountSettings;
    @MockitoSpyBean private TelegramProperties telegramSettings;
    @MockitoSpyBean private SocialProviderGate socialGate;

    private TelegramWebhookTestSupport webhook;
    private TelegramLinkTestSupport guests;
    private TelegramAccountTestSupport data;

    @BeforeEach
    void setUpTelegram() {
        webhook = new TelegramWebhookTestSupport(restTemplate);
        guests = new TelegramLinkTestSupport(jdbcTemplate, passwordEncoder);
        data = new TelegramAccountTestSupport(jdbcTemplate, passwordEncoder);
    }

    // ── fixture ─────────────────────────────────────────────────────────────

    /** A guest phone with its link booking and an ACTIVE guest link in {@code chat}. */
    private record Guest(String phone, long chat, UUID bookingId) {
    }

    /** A seeded CLIENT account on a guest's phone. */
    private record Account(UUID id, Guest guest) {
    }

    private Guest guest() {
        return guest(newPhone(), CHATS.incrementAndGet(), Duration.ofDays(1), Duration.ofHours(1));
    }

    private Guest guest(String phone, long chat, Duration bookingAge, Duration linkAge) {
        UUID booking = guests.guestBooking(phone);
        age(booking, bookingAge);
        guestLink(phone, chat, clock.instant().minus(linkAge), clock.instant().minus(bookingAge));
        return new Guest(phone, chat, booking);
    }

    private void age(UUID booking, Duration age) {
        jdbcTemplate.update("UPDATE bookings SET created_at = ? WHERE id = ?",
                Timestamp.from(clock.instant().minus(age)), booking);
    }

    private void guestLink(String phone, long chat, Instant linkedAt) {
        guestLink(phone, chat, linkedAt, linkedAt);
    }

    private void guestLink(String phone, long chat, Instant linkedAt, Instant smsProvedAt) {
        jdbcTemplate.update("INSERT INTO telegram_links (id, phone_hash, chat_id, status, linked_at, "
                        + "status_changed_at, sms_proved_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?, ?)", UUID.randomUUID(),
                phoneHasher.hash(phone).hash(), chat, Timestamp.from(linkedAt), Timestamp.from(linkedAt),
                Timestamp.from(smsProvedAt));
    }

    private Account account(Guest guest) {
        return new Account(seedAccount("CLIENT", newEmail(), true, guest.phone(), PASSWORD), guest);
    }

    /** What the phone verification does: the hook inside a transaction, the task after its commit. */
    private void verified(UUID userId) {
        transactions.executeWithoutResult(status -> offer.askAfterCommit(userId, Role.CLIENT));
    }

    private Account asked() {
        Account account = account(guest());
        verified(account.id());
        assertAsked(account.guest().chat());
        return account;
    }

    private void assertAsked(long chat) {
        verify(telegram).sendWaiting(chat, QUESTION, BUTTONS);
        assertThat(questions(chat)).isEqualTo(1);
    }

    private void assertNotAsked() {
        verify(telegram, never()).sendWaiting(anyLong(), anyString(), anyList());
        assertThat(count("SELECT count(*) FROM telegram_account_link_tokens WHERE question_phone_hash IS NOT NULL"))
                .isZero();
    }

    private int questions(long chat) {
        return count("SELECT count(*) FROM telegram_account_link_tokens WHERE question_phone_hash IS NOT NULL "
                + "AND claimed_chat_id = ?", chat);
    }

    private int accountLinksOf(UUID userId) {
        return count("SELECT count(*) FROM telegram_account_links WHERE user_id = ?", userId);
    }

    private int linksInChat(long chat) {
        return count("SELECT count(*) FROM telegram_account_links WHERE chat_id = ?", chat);
    }

    private JsonNode send(String update) throws Exception {
        ResponseEntity<String> response = webhook.post(update);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
        return response.getBody() == null ? null : objectMapper.readTree(response.getBody());
    }

    private JsonNode tap(long chat) throws Exception {
        return send(TelegramWebhookTestSupport.text(chat, CONFIRM));
    }

    private static List<String> buttonsOf(JsonNode reply) {
        List<String> labels = new ArrayList<>();
        reply.path("reply_markup").path("keyboard").forEach(row -> row.forEach(
                button -> labels.add(button.path("text").asText())));
        return labels;
    }

    private static void assertConnected(JsonNode reply) {
        assertThat(reply.path("text").asText()).isEqualTo(TelegramBotReplies.ACCOUNT_LINKED);
    }

    private static void assertHelp(JsonNode reply) {
        assertThat(reply.path("text").asText()).isEqualTo(TelegramBotReplies.HELP_APP);
        assertThat(buttonsOf(reply)).containsExactly(UNSUBSCRIBE);
    }

    // ── asked ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("asked: every way of proving a phone")
    class Asked {

        private UUID userOf(String phone) {
            return jdbcTemplate.queryForObject("SELECT id FROM users WHERE phone_number = ?", UUID.class, phone);
        }

        private Map<String, Object> registration(Map<String, Object> extra, String phone) {
            Map<String, Object> body = new HashMap<>(extra);
            body.put("registrationTicket", ticketFor(phone));
            body.put("role", "CLIENT");
            body.put("firstName", "Олена");
            return consent(body);
        }

        private void assertAskedThenTapLinks(Guest guest, UUID userId) throws Exception {
            assertAsked(guest.chat());
            assertConnected(tap(guest.chat()));
            assertThat(accountLinksOf(userId)).isEqualTo(1);
            assertThat(questions(guest.chat())).isZero();
            assertThat(count("SELECT count(*) FROM in_app_notification WHERE recipient_user_id = ? "
                    + "AND type = 'SECURITY_TELEGRAM_LINKED'", userId)).isEqualTo(1);
        }

        @Test
        @DisplayName("registration: exact text, both buttons, a 7-day question; the tap links; an app booking arrives")
        void should_askThenLinkThenDeliver_when_guestRegisters() throws Exception {
            Guest guest = guest();

            ResponseEntity<String> registered = post("/api/v1/auth/register",
                    registration(Map.of("password", PASSWORD), guest.phone()));

            assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(200);
            UUID userId = userOf(guest.phone());
            assertThat(jdbcTemplate.queryForObject("SELECT expires_at - created_at = interval '7 days' "
                    + "FROM telegram_account_link_tokens WHERE user_id = ?", Boolean.class, userId)).isTrue();
            assertAskedThenTapLinks(guest, userId);
            assertAppBookingArrives(guest.chat(), userId);
        }

        /** An app booking of the client, declined by the salon over HTTP. */
        private void assertAppBookingArrives(long chat, UUID userId) throws Exception {
            var fixtures = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
            var salon = fixtures.createSalon("tg772-g2a-" + UUID.randomUUID() + "@beautica.test");
            UUID service = fixtures.createSalonService(salon.salonId(), salon.masterId());
            jdbcTemplate.update("UPDATE users SET first_name = 'Марія', last_name = 'Левченко' "
                    + "WHERE id = (SELECT user_id FROM masters WHERE id = ?)", salon.masterId());
            UUID booking = UUID.randomUUID();
            jdbcTemplate.update("INSERT INTO bookings (id, master_id, master_service_id, salon_id, client_id, status, "
                            + "starts_at, ends_at, price_at_booking, duration_minutes_at_booking, "
                            + "buffer_minutes_at_booking, booking_source, created_at, updated_at) VALUES (?, ?, ?, ?, ?, "
                            + "'CONFIRMED', NOW() + interval '3 days', NOW() + interval '3 days 30 minutes', 500.00, "
                            + "30, 0, 'APP', NOW(), NOW())",
                    booking, salon.masterId(), service, salon.salonId(), userId);
            drainWorker.drain();
            clearInvocations(telegram);

            ResponseEntity<String> declined = exchangeAs(fixtures.tokenFor(salon.ownerEmail()), HttpMethod.PATCH,
                    "/api/v1/bookings/" + booking + "/decline", Map.of("cancellationReason", "PROVIDER_UNAVAILABLE"));
            assertThat(declined.getStatusCode().value()).isEqualTo(204);
            drainWorker.drain();

            verify(telegram).sendWaiting(eq(chat), org.mockito.ArgumentMatchers.startsWith("Ваш запис скасовано\n"));
        }

        @Test
        @DisplayName("Google sign-up")
        void should_ask_when_guestSignsUpWithGoogle() throws Exception {
            Guest guest = guest();
            Map<String, Object> social = Map.of("socialTicket", signupTicket("g-" + UUID.randomUUID()));

            ResponseEntity<String> registered = post(REGISTER_URL, registration(social, guest.phone()));

            assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(201);
            assertAskedThenTapLinks(guest, userOf(guest.phone()));
        }

        @Test
        @DisplayName("Apple sign-up is asked too (the Google ticket re-labelled APPLE, the provider gate opened)")
        void should_ask_when_guestSignsUpWithApple() throws Exception {
            doNothing().when(socialGate).requireEnabled(SocialProvider.APPLE);
            Guest guest = guest();
            String ticket = signupTicket("a-" + UUID.randomUUID());
            jdbcTemplate.update("UPDATE social_signup_ticket SET provider = 'APPLE' WHERE token_hash = ?",
                    sha256Hex(ticket));

            ResponseEntity<String> registered = post(REGISTER_URL,
                    registration(Map.of("socialTicket", ticket), guest.phone()));

            assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(201);
            UUID userId = userOf(guest.phone());
            assertThat(count("SELECT count(*) FROM user_identity WHERE user_id = ? AND provider = 'APPLE'", userId))
                    .isEqualTo(1);
            assertAskedThenTapLinks(guest, userId);
        }

        private void proveNewPhone(String token, String phone, String password) {
            assertThat200(postAs(token, "/api/v1/users/me/phone/otp/send", Map.of("phone", phone)));
            Map<String, Object> verify = new HashMap<>(Map.of("phone", phone, "code", lastCodeSentTo(phone)));
            if (password != null) {
                verify.put("currentPassword", password);
            }
            assertThat200(postAs(token, "/api/v1/users/me/phone/otp/verify", verify));
        }

        @Test
        @DisplayName("first phone of an account")
        void should_ask_when_firstPhoneAdded() throws Exception {
            Guest guest = guest();
            String email = newEmail();
            UUID userId = seedAccount("CLIENT", email, true, null, PASSWORD);

            proveNewPhone(accessToken(email), guest.phone(), null);

            assertAskedThenTapLinks(guest, userId);
        }

        @Test
        @DisplayName("phone change to a guest's number")
        void should_ask_when_phoneChanged() throws Exception {
            Guest guest = guest();
            String email = newEmail();
            UUID userId = seedAccount("CLIENT", email, true, newPhone(), PASSWORD);

            proveNewPhone(accessToken(email), guest.phone(), PASSWORD);

            assertAskedThenTapLinks(guest, userId);
        }

        @Test
        @DisplayName("the same number confirmed again starts no task")
        void should_startNoTask_when_sameNumberConfirmedAgain() {
            Guest guest = guest();
            String email = newEmail();
            seedAccount("CLIENT", email, true, guest.phone(), PASSWORD);
            String token = accessToken(email);
            clearInvocations(detailsExecutor);

            proveNewPhone(token, guest.phone(), PASSWORD);

            verify(detailsExecutor, never()).execute(any());
            assertNotAsked();
        }

        @Test
        @DisplayName("a rolled-back registration starts no task")
        void should_startNoTask_when_registrationRollsBack() {
            Guest guest = guest();
            String ticket = ticketFor(guest.phone());
            var consent = new RegisterRequest(null, "pw", SelfRegistrationRole.CLIENT, "Олена", null, null, null,
                    true, "2026-10-20", "2026-10-20", ticket);
            clearInvocations(detailsExecutor);

            transactions.executeWithoutResult(status -> {
                phoneRegistration.register(new PhoneRegistrationService.PhoneAccount(ticket,
                        passwordEncoder.encode(PASSWORD), Role.CLIENT, "Олена", null, null, consent));
                status.setRollbackOnly();
            });

            verify(detailsExecutor, never()).execute(any());
            assertNotAsked();
        }

        @Test
        @DisplayName("the task runs off the request thread; a phone changed before it runs gets no question")
        void should_sendNothingUntilTaskRuns_andNothingForTheOldNumber() {
            List<Runnable> tasks = new ArrayList<>();
            doAnswer(invocation -> tasks.add(invocation.getArgument(0))).when(detailsExecutor).execute(any());
            Account account = account(guest());

            verified(account.id());

            assertThat(tasks).hasSize(1);
            assertNotAsked();
            jdbcTemplate.update("UPDATE users SET phone_number = ? WHERE id = ?", newPhone(), account.id());
            tasks.get(0).run();
            assertNotAsked();
        }

        @Test
        @DisplayName("a full executor: the registration succeeds, no question, no token")
        void should_registerAnyway_when_executorIsFull() {
            doThrow(new TaskRejectedException("queue full")).when(detailsExecutor).execute(any());
            Guest guest = guest();

            ResponseEntity<String> registered = post("/api/v1/auth/register",
                    registration(Map.of("password", PASSWORD), guest.phone()));

            assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(200);
            assertNotAsked();
        }

        @ParameterizedTest
        @ValueSource(classes = {TelegramRecipientGoneException.class, TelegramDeliveryException.class})
        @DisplayName("a failed send deletes the question without a retry; only a 403 blocks the guest link")
        void should_deleteQuestion_when_sendFails(Class<? extends RuntimeException> failure) {
            doThrow(org.mockito.Mockito.mock(failure)).when(telegram).sendWaiting(anyLong(), anyString(), anyList());
            Account account = account(guest());

            verified(account.id());

            verify(telegram, times(1)).sendWaiting(anyLong(), anyString(), anyList());
            assertThat(questions(account.guest().chat())).isZero();
            assertThat(jdbcTemplate.queryForObject("SELECT status FROM telegram_links WHERE chat_id = ?",
                    String.class, account.guest().chat()))
                    .isEqualTo(failure == TelegramRecipientGoneException.class ? "BLOCKED" : "ACTIVE");
        }
    }

    // ── not asked ───────────────────────────────────────────────────────────

    enum Spoil {
        QUESTION_OFF, CHANNEL_OFF, ROLE_OFF, REVIEW_ACCOUNT, INACTIVE, GUEST_LINK_BLOCKED, ACCOUNT_LINK_ACTIVE,
        ACCOUNT_LINK_BLOCKED, CHAT_OF_ANOTHER_ACCOUNT, NEWER_GUEST_PHONE_IN_CHAT, NO_SIM_PROOF
    }

    @Nested
    @DisplayName("not asked, one condition at a time")
    class NotAsked {

        private void accountLink(UUID userId, long chat, String status) {
            jdbcTemplate.update("INSERT INTO telegram_account_links (user_id, phone_hash, chat_id, status, linked_at, "
                    + "status_changed_at) VALUES (?, ?, ?, ?, NOW(), NOW())", userId, new byte[32], chat, status);
        }

        private void spoil(Spoil spoil, Account account) {
            UUID id = account.id();
            long chat = account.guest().chat();
            switch (spoil) {
                case QUESTION_OFF -> doReturn(false).when(accountSettings).question();
                case CHANNEL_OFF -> doReturn(false).when(telegramSettings).enabled();
                case ROLE_OFF -> doReturn(false).when(accountSettings).allows(Role.CLIENT);
                case REVIEW_ACCOUNT -> jdbcTemplate.update(
                        "UPDATE users SET is_review_account = true WHERE id = ?", id);
                case INACTIVE -> jdbcTemplate.update("UPDATE users SET is_active = false WHERE id = ?", id);
                case GUEST_LINK_BLOCKED -> jdbcTemplate.update(
                        "UPDATE telegram_links SET status = 'BLOCKED' WHERE chat_id = ?", chat);
                case ACCOUNT_LINK_ACTIVE -> accountLink(id, chat + 500, "ACTIVE");
                case ACCOUNT_LINK_BLOCKED -> accountLink(id, chat + 500, "BLOCKED");
                case CHAT_OF_ANOTHER_ACCOUNT -> accountLink(
                        seedAccount("CLIENT", newEmail(), true, newPhone(), PASSWORD), chat, "ACTIVE");
                case NEWER_GUEST_PHONE_IN_CHAT -> guestLink(newPhone(), chat, clock.instant());
                case NO_SIM_PROOF -> jdbcTemplate.update(
                        "UPDATE telegram_links SET sms_proved_at = NULL WHERE chat_id = ?", chat);
            }
        }

        /** The attach of B527, after the current phone was verified. */
        private void attach(Account account) {
            Instant at = clock.instant();
            jdbcTemplate.update("UPDATE bookings SET client_id = ?, guest_phone = NULL, client_link_reason = "
                    + "'PHONE_VERIFIED', client_linked_at = ? WHERE id = ?", account.id(), Timestamp.from(at),
                    account.guest().bookingId());
        }

        @Test
        @DisplayName("control: the untouched fixture is asked")
        void should_ask_when_fixtureUntouched() {
            asked();
        }

        @Test
        @DisplayName("the attach of the link booking changes nothing: the proof is on the link")
        void should_ask_when_bookingAlreadyAttached() {
            Account account = account(guest());
            attach(account);

            verified(account.id());

            assertAsked(account.guest().chat());
        }

        @ParameterizedTest
        @EnumSource(Spoil.class)
        void should_notAsk_when_oneConditionSpoiled(Spoil spoil) {
            Account account = account(guest());
            spoil(spoil, account);

            verified(account.id());

            assertNotAsked();
        }

        @ParameterizedTest
        @EnumSource(value = Spoil.class, names = {"QUESTION_OFF", "CHANNEL_OFF", "ROLE_OFF"})
        @DisplayName("a switch off starts no task at all")
        void should_startNoTask_when_switchOff(Spoil spoil) {
            Account account = account(guest());
            spoil(spoil, account);
            clearInvocations(detailsExecutor);

            verified(account.id());

            verify(detailsExecutor, never()).execute(any());
        }

        @Test
        @DisplayName("a provider is never asked: no task")
        void should_startNoTask_when_provider() {
            Account account = account(guest());
            clearInvocations(detailsExecutor);

            transactions.executeWithoutResult(
                    status -> offer.askAfterCommit(account.id(), Role.INDEPENDENT_MASTER));

            verify(detailsExecutor, never()).execute(any());
        }

        @Test
        @DisplayName("one chat with two phones: only the phone linked last is asked")
        void should_askOnlyTheNewest_when_chatHasTwoPhones() {
            Guest older = guest(newPhone(), CHATS.incrementAndGet(), Duration.ofDays(2), Duration.ofHours(2));
            Guest newer = guest(newPhone(), older.chat(), Duration.ofDays(1), Duration.ofHours(1));
            Account first = account(older);
            Account second = account(newer);

            verified(first.id());
            assertNotAsked();
            verified(second.id());

            assertAsked(newer.chat());
        }
    }

    // ── SIM proof ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("SIM proof: the last SMS code, at most 90 days old")
    class SimProof {

        private static final Duration LIMIT = Duration.ofDays(90);

        private Account accountWithCodeAged(Duration age) {
            return account(guest(newPhone(), CHATS.incrementAndGet(), age, Duration.ofHours(1)));
        }

        @Test
        @DisplayName("exactly 90 days is asked")
        void should_ask_when_codeExactly90DaysOld() {
            Account account = accountWithCodeAged(LIMIT);

            verified(account.id());

            assertAsked(account.guest().chat());
        }

        @Test
        @DisplayName("90 days and one second is not")
        void should_notAsk_when_codeOlderThan90Days() {
            verified(accountWithCodeAged(LIMIT.plusSeconds(1)).id());

            assertNotAsked();
        }

        @Test
        @DisplayName("shared again yesterday, proof 91 days old; a later booking does not count")
        void should_notAsk_when_onlyTheShareIsFresh() {
            Guest guest = guest(newPhone(), CHATS.incrementAndGet(), Duration.ofDays(91), Duration.ofDays(1));
            age(guests.guestBooking(guest.phone()), Duration.ofHours(1));

            verified(account(guest).id());

            assertNotAsked();
        }

        @ParameterizedTest
        @ValueSource(longs = {0, 1})
        @DisplayName("the date is checked again at the tap")
        void should_linkOnlyWithin90Days_when_tapped(long secondsOver) throws Exception {
            Account account = accountWithCodeAged(Duration.ofDays(89));
            verified(account.id());
            clock.set(clock.instant().plus(Duration.ofDays(1)).plusSeconds(secondsOver));

            JsonNode reply = tap(account.guest().chat());

            if (secondsOver == 0) {
                assertConnected(reply);
            } else {
                assertHelp(reply);
                assertThat(accountLinksOf(account.id())).isZero();
            }
        }
    }

    // ── tap ─────────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("the tap")
    class Tap {

        @ParameterizedTest
        @ValueSource(longs = {-1, 1})
        @DisplayName("seven days: one second before links, one second after does not")
        void should_respectTheSevenDays_when_tapped(long aroundExpiry) throws Exception {
            Account account = asked();
            clock.set(clock.instant().plus(Duration.ofDays(7)).plusSeconds(aroundExpiry));

            JsonNode reply = tap(account.guest().chat());

            assertThat(accountLinksOf(account.id())).isEqualTo(aroundExpiry < 0 ? 1 : 0);
            assertThat(questions(account.guest().chat())).as("every tap that finds it deletes it").isZero();
            if (aroundExpiry > 0) {
                assertHelp(reply);
            }
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        @DisplayName("the tap queues the notice email for a confirmed address, and none for an unconfirmed one")
        void should_queueTheNoticeEmail_when_tapped(boolean confirmed) throws Exception {
            Guest guest = guest();
            Account account = new Account(seedAccount("CLIENT", newEmail(), confirmed, guest.phone(), PASSWORD),
                    guest);
            verified(account.id());

            assertConnected(tap(guest.chat()));

            assertThat(count("SELECT count(*) FROM notification_outbox WHERE event_type = 'TELEGRAM_LINKED_EMAIL' "
                    + "AND aggregate_id = ?", account.id())).isEqualTo(confirmed ? 1 : 0);
        }

        @Test
        @DisplayName("group chat, foreign sender or another spelling link nothing and keep the question")
        void should_keepQuestion_when_notTheExactTap() throws Exception {
            Account account = asked();
            long chat = account.guest().chat();

            send(TelegramWebhookTestSupport.chatMessage(chat, "group", chat, CONFIRM));
            send(TelegramWebhookTestSupport.chatMessage(chat, "private", chat + 1, CONFIRM));
            send(TelegramWebhookTestSupport.text(chat, "так, надсилати"));

            assertThat(linksInChat(chat)).isZero();
            assertThat(questions(chat)).isEqualTo(1);
        }

        @Test
        @DisplayName("the phone changed underneath (by hand): help")
        void should_answerHelp_when_phoneHashDiffers() throws Exception {
            Account account = asked();
            jdbcTemplate.update("UPDATE users SET phone_number = ? WHERE id = ?", newPhone(), account.id());

            assertHelp(tap(account.guest().chat()));
            assertThat(accountLinksOf(account.id())).isZero();
        }

        @Test
        @DisplayName("an account link that appeared meanwhile (any status) is not replaced by the tap")
        void should_keepExistingLink_when_tapped() throws Exception {
            Account account = asked();
            long chat = account.guest().chat();
            jdbcTemplate.update("INSERT INTO telegram_account_links (user_id, phone_hash, chat_id, status, "
                    + "linked_at, status_changed_at) VALUES (?, ?, ?, 'BLOCKED', NOW(), NOW())",
                    account.id(), new byte[32], chat + 500);

            assertHelp(tap(chat));

            assertThat(linksInChat(chat + 500)).isEqualTo(1);
            assertThat(linksInChat(chat)).isZero();
        }

        @Test
        @DisplayName("the orphan job deleted the guest link: the tap still links")
        void should_link_when_guestLinkGone() throws Exception {
            Account account = asked();
            jdbcTemplate.update("DELETE FROM telegram_links WHERE chat_id = ?", account.guest().chat());

            assertConnected(tap(account.guest().chat()));
        }

        @Test
        @DisplayName("the guest link moved to another chat: help")
        void should_answerHelp_when_guestLinkMoved() throws Exception {
            Account account = asked();
            jdbcTemplate.update("UPDATE telegram_links SET chat_id = ? WHERE chat_id = ?",
                    account.guest().chat() + 500, account.guest().chat());

            assertHelp(tap(account.guest().chat()));
            assertThat(accountLinksOf(account.id())).isZero();
        }

        @Test
        @DisplayName("another phone linked this chat after the question: help")
        void should_answerHelp_when_newerGuestLinkInChat() throws Exception {
            Account account = asked();
            guestLink(newPhone(), account.guest().chat(), clock.instant().plusSeconds(60));

            assertHelp(tap(account.guest().chat()));
            assertThat(accountLinksOf(account.id())).isZero();
        }

        @Test
        @DisplayName("the question was switched off meanwhile: help, nothing linked")
        void should_answerHelp_when_switchedOffBeforeTap() throws Exception {
            Account account = asked();
            doReturn(false).when(accountSettings).question();

            assertHelp(tap(account.guest().chat()));
            assertThat(accountLinksOf(account.id())).isZero();
        }

        @Test
        @DisplayName("a second tap answers «connected»; after /stop it answers help")
        void should_answerConnectedThenHelp_when_tappedTwiceThenStopped() throws Exception {
            Account account = asked();
            long chat = account.guest().chat();
            assertConnected(tap(chat));

            assertConnected(tap(chat));
            send(TelegramWebhookTestSupport.text(chat, "/stop"));

            assertHelp(tap(chat));
            assertThat(accountLinksOf(account.id())).isZero();
        }
    }

    // ── what removes the question, and what does not ────────────────────────

    enum Removal {
        STOP, BLOCK, APP_SWITCH_OFF, PHONE_CHANGE, ACCOUNT_DELETED
    }

    @Nested
    @DisplayName("the question's life")
    class Life {

        private String tokenOfClient(UUID userId) {
            return accessToken(jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class,
                    userId));
        }

        @ParameterizedTest
        @EnumSource(Removal.class)
        @DisplayName("gone after /stop, a block, the app switch, a phone change, a deletion; a tap then links nothing")
        void should_removeQuestion_when(Removal removal) throws Exception {
            Account account = asked();
            long chat = account.guest().chat();

            switch (removal) {
                case STOP -> send(TelegramWebhookTestSupport.text(chat, "/stop"));
                case BLOCK -> send(TelegramWebhookTestSupport.membership(chat, "kicked"));
                case APP_SWITCH_OFF -> assertThat(exchangeAs(tokenOfClient(account.id()), HttpMethod.DELETE,
                        "/api/v1/users/me/telegram", null).getStatusCode().value()).isEqualTo(204);
                case PHONE_CHANGE -> changePhone(account);
                case ACCOUNT_DELETED -> accountDeletion.deleteOwnAccount(account.id(), null);
            }

            assertThat(questions(chat)).isZero();
            tap(chat);
            assertThat(linksInChat(chat)).isZero();
        }

        private void changePhone(Account account) {
            String token = tokenOfClient(account.id());
            String next = newPhone();
            assertThat200(postAs(token, "/api/v1/users/me/phone/otp/send", Map.of("phone", next)));
            assertThat200(postAs(token, "/api/v1/users/me/phone/otp/verify",
                    Map.of("phone", next, "code", lastCodeSentTo(next), "currentPassword", PASSWORD)));
        }

        private void share(String rawToken, long chat, String phone) throws Exception {
            send(TelegramWebhookTestSupport.text(chat, "/start " + rawToken));
            send(TelegramWebhookTestSupport.contact(chat, phone.substring(1), chat));
        }

        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        @DisplayName("a new link of the account, from the settings or the website, in another chat, removes it")
        void should_removeQuestion_when_accountLinksElsewhere(boolean fromSettings) throws Exception {
            Account account = asked();
            long chat = account.guest().chat();
            String url = fromSettings
                    ? accountLinks.issueForSettings(account.id()).orElseThrow().url()
                    : accountLinks.issueForBookingPage(accountLinks.offeredPage(CancelTokenHasher.hash(
                            data.booking(new TelegramAccountTestSupport.Client(account.id(), account.guest().phone()))
                                    .cancelToken())).orElseThrow()).orElseThrow().url();

            share(TelegramAccountTestSupport.rawToken(url), chat + 500, account.guest().phone());

            assertThat(linksInChat(chat + 500)).isEqualTo(1);
            assertThat(questions(chat)).isZero();
            assertHelp(tap(chat));
            assertThat(linksInChat(chat)).isZero();
        }

        @Test
        @DisplayName("a share, both kinds of Start and a sixth settings token leave it alone")
        void should_keepQuestion_when_shareStartOrMoreTokens() throws Exception {
            Account account = asked();
            long chat = account.guest().chat();
            var other = data.client();
            String otherToken = TelegramAccountTestSupport.rawToken(
                    accountLinks.issueForSettings(other.id()).orElseThrow().url());

            JsonNode shared = send(TelegramWebhookTestSupport.contact(chat, account.guest().phone().substring(1),
                    chat));
            assertThat(shared.path("text").asText()).as("a share never uses the question token")
                    .isEqualTo(TelegramBotReplies.HELP_APP);
            assertThat(linksInChat(chat)).isZero();
            send(TelegramWebhookTestSupport.text(chat, "/start " + otherToken));
            send(TelegramWebhookTestSupport.text(chat, "/start " + TelegramLinkTestSupport.rawToken(
                    guestLinks.issueForBooking(account.guest().bookingId(), account.guest().phone()))));
            for (int i = 0; i < 6; i++) {
                accountLinks.issueForSettings(account.id());
            }

            assertThat(questions(chat)).isEqualTo(1);
        }

        @Test
        @DisplayName("«Відписатися від Telegram» also ends the chat's guest links, of two phones")
        void should_endBothGuestLinks_when_unsubscribeTapped() throws Exception {
            Account account = asked();
            long chat = account.guest().chat();
            guestLink(newPhone(), chat, clock.instant());

            send(TelegramWebhookTestSupport.text(chat, UNSUBSCRIBE));

            assertThat(count("SELECT count(*) FROM telegram_links WHERE chat_id = ?", chat)).isZero();
            assertThat(questions(chat)).isZero();
        }

        @Test
        @DisplayName("the daily purge removes an expired question")
        void should_purgeQuestion_when_expired() {
            Account account = asked();

            retention.purgeExpiredTokens(clock.instant().plus(Duration.ofDays(7)).plusSeconds(1), 100, 1);

            assertThat(questions(account.guest().chat())).isZero();
        }
    }

    // ── resold number (D30), honest guests, ruling 27 ───────────────────────

    /** A CONFIRMED booking's own page: its row and raw token. */
    private record Page(UUID bookingId, String phone, GuestCancelToken token) {
    }

    private static final AtomicLong SLOTS = new AtomicLong();

    /** A booking confirmed now (test clock), far enough ahead that the clock can move past the 90 days. */
    private Page page(String phone) {
        UUID booking = guests.guestBooking(phone);
        GuestCancelToken token = GuestCancelToken.generate();
        Instant startsAt = clock.instant().plus(Duration.ofDays(200))
                .plus(Duration.ofHours(2 * SLOTS.incrementAndGet()));
        jdbcTemplate.update("UPDATE bookings SET status = 'CONFIRMED', starts_at = ?, ends_at = ?, created_at = ?, "
                        + "cancel_token_hash = ? WHERE id = ?", Timestamp.from(startsAt),
                Timestamp.from(startsAt.plus(Duration.ofHours(1))), Timestamp.from(clock.instant()),
                CancelTokenHasher.hash(token), booking);
        return new Page(booking, phone, token);
    }

    /** The real path: the page's link token, «Start», own contact share. */
    private void connectFrom(Page page, long chat) throws Exception {
        ResponseEntity<String> issued = post("/api/v1/book/telegram/link-token",
                Map.of("cancelToken", page.token().value()));
        assertThat(issued.getStatusCode().value()).as(issued.getBody()).isEqualTo(200);
        String url = json(issued).path("url").asText();
        send(TelegramWebhookTestSupport.text(chat, "/start " + TelegramAccountTestSupport.rawToken(url)));
        assertThat(send(TelegramWebhookTestSupport.contact(chat, page.phone().substring(1), chat))
                .path("text").asText()).isEqualTo(TelegramBotReplies.LINKED);
    }

    /** A guest message naming the page, through the router: Telegram when linked, else SMS. */
    private void message(Page page, GuestMessageKind kind) {
        router.deliver(kind, page.phone(), "Beautica: запис\n" + cancelUrls.build(page.token()));
    }

    private void assertReached(long chat, Page page) {
        verify(telegram).sendWaiting(eq(chat), org.mockito.ArgumentMatchers.contains(page.token().value()));
    }

    private void stop(long chat) throws Exception {
        send(TelegramWebhookTestSupport.text(chat, "/stop"));
    }

    /** The bot is blocked: the guest link reads BLOCKED, so its pages offer a fresh link again. */
    private void kick(long chat) throws Exception {
        send(TelegramWebhookTestSupport.membership(chat, "kicked"));
    }

    private Instant provedAt(long chat) {
        Timestamp value = jdbcTemplate.queryForObject("SELECT sms_proved_at FROM telegram_links WHERE chat_id = ?",
                Timestamp.class, chat);
        return value == null ? null : value.toInstant();
    }

    private Instant createdAt(Page page) {
        return jdbcTemplate.queryForObject("SELECT created_at FROM bookings WHERE id = ?", Timestamp.class,
                page.bookingId()).toInstant();
    }

    private void later(Duration by) {
        clock.set(clock.instant().plus(by));
    }

    private void verifyPhoneOfNewClient(String phone) {
        verified(seedAccount("CLIENT", newEmail(), true, phone, PASSWORD));
    }

    @Nested
    @DisplayName("resold number: a page the bot has sent never proves the number again")
    class ResoldNumber {

        private final String phone = newPhone();
        private final long oldChat = CHATS.incrementAndGet();

        /** The old owner connects from an own booking; 91 days later the number is somebody else's. */
        private Page oldOwnerLinkedLongAgo() throws Exception {
            Page own = page(phone);
            connectFrom(own, oldChat);
            assertThat(provedAt(oldChat)).isEqualTo(createdAt(own));
            later(Duration.ofDays(91));
            return own;
        }

        @Test
        @DisplayName("the audit's path: /stop, share from the new owner's page → linked as guest, no proof, no question")
        void should_notAsk_when_sharedFromTheNewOwnersPage() throws Exception {
            oldOwnerLinkedLongAgo();
            Page theirs = page(phone);
            message(theirs, GuestMessageKind.GUEST_CONFIRMATION);
            assertReached(oldChat, theirs);
            stop(oldChat);

            connectFrom(theirs, oldChat);
            assertThat(provedAt(oldChat)).isNull();
            ResponseEntity<String> registered = post("/api/v1/auth/register", consent(Map.of("password", PASSWORD,
                    "registrationTicket", ticketFor(phone), "role", "CLIENT", "firstName", "Олена")));

            assertThat(registered.getStatusCode().value()).as(registered.getBody()).isEqualTo(200);
            assertNotAsked();
        }

        @Test
        @DisplayName("the next booking: neither the first page nor the reminder's second page proves the number")
        void should_notAsk_when_connectedAgainAfterTheNextBooking() throws Exception {
            oldOwnerLinkedLongAgo();
            Page first = page(phone);
            message(first, GuestMessageKind.GUEST_CONFIRMATION);
            stop(oldChat);
            Page second = page(phone);
            message(second, GuestMessageKind.GUEST_CONFIRMATION);
            verify(sms).send(eq(phone), org.mockito.ArgumentMatchers.contains(second.token().value()));

            connectFrom(first, oldChat);
            assertThat(provedAt(oldChat)).isNull();
            UUID newOwner = seedAccount("CLIENT", newEmail(), true, phone, PASSWORD);
            verified(newOwner);
            assertNotAsked();

            message(second, GuestMessageKind.GUEST_REMINDER_24H);
            assertReached(oldChat, second);
            stop(oldChat);
            connectFrom(second, oldChat);
            assertThat(provedAt(oldChat)).isNull();
            verified(newOwner);
            assertNotAsked();
        }

        @Test
        @DisplayName("shared again in the same chat without /stop: the date stays 91 days old")
        void should_keepOldDate_when_sharedAgainFromMarkedPage() throws Exception {
            Page own = oldOwnerLinkedLongAgo();
            Page theirs = page(phone);
            message(theirs, GuestMessageKind.GUEST_CONFIRMATION);
            kick(oldChat);

            connectFrom(theirs, oldChat);

            assertThat(provedAt(oldChat)).isEqualTo(createdAt(own));
            verifyPhoneOfNewClient(phone);
            assertNotAsked();
        }

        @Test
        @DisplayName("another chat from a marked page: empty, the old chat's date is not inherited")
        void should_notInheritDate_when_anotherChatSharesMarkedPage() throws Exception {
            Page own = page(phone);
            connectFrom(own, oldChat);
            Page other = page(phone);
            message(other, GuestMessageKind.GUEST_CONFIRMATION);
            kick(oldChat);
            long chat = CHATS.incrementAndGet();

            connectFrom(other, chat);

            assertThat(provedAt(chat)).isNull();
            verifyPhoneOfNewClient(phone);
            assertNotAsked();
        }

        @Test
        @DisplayName("control: the new owner connects from the page of a booking confirmed by SMS → asked, tap links")
        void should_ask_when_newOwnerConnectsFromAnUnmarkedPage() throws Exception {
            oldOwnerLinkedLongAgo();
            stop(oldChat);
            Page theirs = page(phone);
            message(theirs, GuestMessageKind.GUEST_CONFIRMATION);
            long chat = CHATS.incrementAndGet();
            connectFrom(theirs, chat);
            UUID newOwner = seedAccount("CLIENT", newEmail(), true, phone, PASSWORD);

            verified(newOwner);

            assertAsked(chat);
            assertConnected(tap(chat));
            assertThat(accountLinksOf(newOwner)).isEqualTo(1);
        }
    }

    @Nested
    @DisplayName("honest guests")
    class HonestGuests {

        private final String phone = newPhone();
        private final long chat = CHATS.incrementAndGet();

        @Test
        @DisplayName("connected on the done page, got the details and a reminder, registers on day 90 → asked")
        void should_ask_when_messagesFollowedTheShare() throws Exception {
            Page own = page(phone);
            connectFrom(own, chat);
            router.deliverTelegramOnly(chat, "Beautica: запис\n" + cancelUrls.build(own.token()));
            message(own, GuestMessageKind.GUEST_REMINDER_24H);
            later(Duration.ofDays(90));

            verifyPhoneOfNewClient(phone);

            assertAsked(chat);
        }

        @Test
        @DisplayName("blocked bot, a new booking confirmed by SMS only, connects again → the newer date")
        void should_takeNewerDate_when_connectedAgainFromUnmarkedPage() throws Exception {
            connectFrom(page(phone), chat);
            kick(chat);
            later(Duration.ofDays(30));
            Page next = page(phone);
            message(next, GuestMessageKind.GUEST_CONFIRMATION);
            verify(telegram, never()).sendWaiting(anyLong(), anyString());

            connectFrom(next, chat);

            assertThat(provedAt(chat)).isEqualTo(createdAt(next));
        }

        @Test
        @DisplayName("only a walk-in page → not asked")
        void should_notAsk_when_onlyWalkInPage() throws Exception {
            Page walkIn = page(phone);
            jdbcTemplate.update("UPDATE bookings SET booking_source = 'STAFF', created_by_user_id = "
                    + "(SELECT user_id FROM masters WHERE id = bookings.master_id) WHERE id = ?", walkIn.bookingId());
            connectFrom(walkIn, chat);

            verifyPhoneOfNewClient(phone);

            assertThat(provedAt(chat)).isNull();
            assertNotAsked();
        }

        @Test
        @DisplayName("a booking older than the release (empty flag) → not asked")
        void should_notAsk_when_flagEmpty() throws Exception {
            Page old = page(phone);
            jdbcTemplate.update("UPDATE bookings SET guest_page_sms_only = NULL WHERE id = ?", old.bookingId());
            connectFrom(old, chat);

            verifyPhoneOfNewClient(phone);

            assertThat(provedAt(chat)).isNull();
            assertNotAsked();
        }
    }

    @Nested
    @DisplayName("ruling 27: a new account link deletes the open question of its chat")
    class OtherAccountInChat {

        private TelegramAccountTestSupport.Client startOtherShare(long chat) throws Exception {
            var other = data.client();
            String url = accountLinks.issueForSettings(other.id()).orElseThrow().url();
            send(TelegramWebhookTestSupport.text(chat, "/start " + TelegramAccountTestSupport.rawToken(url)));
            return other;
        }

        @Test
        @DisplayName("a share connects B here: A's question is gone, the tap answers for B, A has no link")
        void should_deleteQuestion_when_anotherAccountLinksThisChat() throws Exception {
            Account first = asked();
            long chat = first.guest().chat();
            var other = startOtherShare(chat);

            send(TelegramWebhookTestSupport.contact(chat, other.contact(), chat));

            assertThat(questions(chat)).isZero();
            assertConnected(tap(chat));
            assertThat(accountLinksOf(other.id())).isEqualTo(1);
            assertThat(accountLinksOf(first.id())).isZero();
        }

        @Test
        @DisplayName("a share with a wrong number leaves the question")
        void should_keepQuestion_when_otherShareMismatches() throws Exception {
            Account first = asked();
            long chat = first.guest().chat();
            startOtherShare(chat);

            send(TelegramWebhookTestSupport.contact(chat, "380990000000", chat));

            assertThat(questions(chat)).isEqualTo(1);
        }
    }
}
