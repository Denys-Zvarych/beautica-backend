package com.beautica.notification.channel;

import com.beautica.booking.GuestMessageExpectedCopy;
import com.beautica.booking.event.GuestReminderDispatcher;
import com.beautica.booking.repository.BookingRepository;
import com.beautica.booking.service.BookingSmsDispatcher;
import com.beautica.booking.service.GuestPageExposure;
import com.beautica.config.TelegramConfig;
import com.beautica.notification.service.NotificationService;
import com.beautica.notification.sms.SmsDeliveryException;
import com.beautica.notification.telegram.TelegramNotAllowListedException;
import com.beautica.review.invite.service.ReviewInviteSendJob;
import com.beautica.review.invite.support.ReviewInviteTestProperties;
import com.beautica.notification.sms.SmsService;
import com.beautica.notification.telegram.TelegramDeliveryException;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.TelegramRecipientGoneException;
import com.beautica.notification.telegram.link.ActiveLink;
import com.beautica.notification.telegram.link.TelegramLinkService;
import com.beautica.notification.telegram.webhook.LinkedBookingDetailsSender;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Optional;
import java.util.UUID;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Phase 408 D2 — one test per resolution branch, plus the SMS-failure propagation and the unrouted-path fence. */
@ExtendWith(MockitoExtension.class)
@DisplayName("GuestMessageRouter — Telegram when linked, SMS otherwise, SMS on every Telegram failure")
class GuestMessageRouterTest {

    private static final String PHONE = "+380501234560";
    private static final String TEXT = "Beautica: Нагадуємо!\nМанікюр у Олена\nЗавтра о 10:00";
    private static final long CHAT_ID = 7_100_000_001L;
    private static final UUID LINK_ID = UUID.fromString("00000000-0000-0000-0000-000000000408");
    private static final GuestMessageKind KIND = GuestMessageKind.GUEST_REMINDER_24H;
    private static final String TELEGRAM_ACCOUNT_DISPATCHER =
            "com.beautica.notification.telegram.account.TelegramAccountDispatcher";
    private static final String ACCOUNT_DETAILS_SENDER =
            "com.beautica.notification.telegram.account.AccountBookingDetailsSender";
    private static final String GUEST_TO_ACCOUNT_OFFER =
            "com.beautica.notification.telegram.account.TelegramGuestToAccountOffer";
    private static final String HOSTILE_TEXT =
            "Beautica: @evil /stop #sale $CASH 💅.to\nhttps://beautica.app/c/Ab3dE5gH7jK9mN1p";
    private static final String HOSTILE_DEFUSED = "Beautica: @\u2060evil /\u2060stop #\u2060sale $\u2060CASH 💅.\u2060to\n"
            + "https://beautica.app/c/Ab3dE5gH7jK9mN1p";

    @Mock
    private SmsService smsService;
    @Mock
    private TelegramMessenger telegramMessenger;
    @Mock
    private TelegramLinkService linkService;
    @Mock
    private GuestPageExposure exposure;

    private SimpleMeterRegistry meters;
    private GuestMessageRouter router;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        router = routerWith(true, true);
    }

    @Test
    @DisplayName("D2.1 flag off → the exact SMS call, no lookup, no Telegram")
    void should_sendSmsOnly_when_flagOff() {
        GuestMessageRouter disabled = routerWith(false, true);

        disabled.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
        verifyNoInteractions(telegramMessenger, linkService);
        assertThat(count("sms", "flag_off")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("D2.2 no ACTIVE link → SMS, Telegram never called")
    void should_sendSms_when_notLinked() {
        when(linkService.findActiveForPhone(PHONE)).thenReturn(Optional.empty());

        router.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
        verifyNoInteractions(telegramMessenger);
        assertThat(count("sms", "not_linked")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("D2.3 ACTIVE link + Telegram OK → Telegram with the identical text, touchLastSent, no SMS")
    void should_sendTelegramOnly_when_linkedAndSendSucceeds() {
        linked();

        router.deliver(KIND, PHONE, TEXT);

        verify(telegramMessenger).sendWaiting(CHAT_ID, TEXT);
        verify(linkService).touchLastSent(LINK_ID);
        verifyNoInteractions(smsService);
        assertThat(count("telegram", "sent")).isEqualTo(1.0);
    }

    /**
     * Phase 435 follow-up ("same sms should be in telegram") — per routed kind, the final copy reaches Telegram (linked)
     * and SMS (not linked) as the SAME string, untouched by the router.
     */
    @ParameterizedTest
    @EnumSource(GuestMessageKind.class)
    @DisplayName("phase 435 follow-up: every routed kind sends the identical final text over Telegram and SMS")
    void should_sendIdenticalTextOnBothChannels_when_anyKindRouted(GuestMessageKind kind) {
        String text = FINAL_TEXTS.get(kind);
        when(linkService.findActiveForPhone(PHONE))
                .thenReturn(Optional.of(new ActiveLink(LINK_ID, CHAT_ID)), Optional.empty());
        ArgumentCaptor<String> telegramText = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> smsText = ArgumentCaptor.forClass(String.class);

        router.deliver(kind, PHONE, text);
        router.deliver(kind, PHONE, text);

        verify(telegramMessenger).sendWaiting(org.mockito.ArgumentMatchers.eq(CHAT_ID), telegramText.capture());
        verify(smsService).send(org.mockito.ArgumentMatchers.eq(PHONE), smsText.capture());
        assertThat(telegramText.getValue()).isEqualTo(smsText.getValue()).isEqualTo(text);
    }

    private static final String SHORT_LINK = "https://beautica.app/c/Ab3dE5gH7jK9mN1p";

    /** The final copy of each routed kind (phase 435 follow-up), with realistic values. */
    private static final java.util.Map<GuestMessageKind, String> FINAL_TEXTS = java.util.Map.of(
            GuestMessageKind.GUEST_CONFIRMATION, GuestMessageExpectedCopy.confirmation(
                    java.time.OffsetDateTime.parse("2026-10-27T14:00:00+02:00"), SHORT_LINK),
            GuestMessageKind.WALK_IN_CONFIRMATION, GuestMessageExpectedCopy.confirmation(
                    java.time.OffsetDateTime.parse("2026-10-27T14:00:00+02:00"), SHORT_LINK),
            GuestMessageKind.GUEST_REMINDER_24H, GuestMessageExpectedCopy.reminder24h(
                    java.time.OffsetDateTime.parse("2026-10-27T14:00:00+02:00"),
                    "Студія Лілія, Марія Левченко", "Хрещатик 10", SHORT_LINK),
            GuestMessageKind.GUEST_REMINDER_2H, GuestMessageExpectedCopy.reminder2h(
                    java.time.OffsetDateTime.parse("2026-10-27T14:00:00+02:00"),
                    "Марія Левченко", "Сагайдачного 3А"),
            GuestMessageKind.GUEST_PROVIDER_CANCELLATION, """
                    Beautica: Ваш запис 26.10.2026 о 10:00 скасовано.

                    Деталі: https://beautica.app/c/Ab3dE5gH7jK9mN1p""",
            GuestMessageKind.GUEST_PROVIDER_RESCHEDULE, """
                    Beautica: Ваш запис перенесено на 27.10.2026 о 12:00.

                    Деталі: https://beautica.app/c/Ab3dE5gH7jK9mN1p""",
            GuestMessageKind.GUEST_REVIEW_INVITE, ReviewInviteTestProperties.PROD_SMS_PREFIX + "token");

    @Test
    @DisplayName("D2.3 a failed touchLastSent after delivery never triggers an SMS or escapes")
    void should_notSendSms_when_touchLastSentFailsAfterDelivery() {
        linked();
        doThrow(new IllegalStateException("db down")).when(linkService).touchLastSent(LINK_ID);

        router.deliver(KIND, PHONE, TEXT);

        verifyNoInteractions(smsService);
    }

    @Test
    @DisplayName("D2.4 recipient gone → exactly one SMS FIRST, then markBlocked(linkId, chatId)")
    void should_markBlockedThenSendSms_when_recipientGone() {
        linked();
        doThrow(new TelegramRecipientGoneException("403 bot was blocked")).when(telegramMessenger).sendWaiting(CHAT_ID, TEXT);

        router.deliver(KIND, PHONE, TEXT);

        InOrder order = inOrder(smsService, linkService);
        order.verify(smsService).send(PHONE, TEXT);
        order.verify(linkService).markBlocked(LINK_ID, CHAT_ID);
        verify(linkService, never()).touchLastSent(any());
        assertThat(count("sms", "gone_fallback")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("D2.4 recipient gone + SMS failing → the SMS failure propagates AND the link is still blocked")
    void should_stillMarkBlocked_when_goneFallbackSmsFails() {
        linked();
        doThrow(new TelegramRecipientGoneException("403")).when(telegramMessenger).sendWaiting(CHAT_ID, TEXT);
        SmsDeliveryException smsFailure = new SmsDeliveryException("turbosms down");
        doThrow(smsFailure).when(smsService).send(PHONE, TEXT);

        assertThatThrownBy(() -> router.deliver(KIND, PHONE, TEXT)).isSameAs(smsFailure);

        verify(linkService).markBlocked(LINK_ID, CHAT_ID);
    }

    @Test
    @DisplayName("D2.4 markBlocked itself failing still ends in the SMS")
    void should_stillSendSms_when_markBlockedFails() {
        linked();
        doThrow(new TelegramRecipientGoneException("403")).when(telegramMessenger).sendWaiting(CHAT_ID, TEXT);
        doThrow(new IllegalStateException("db down")).when(linkService).markBlocked(LINK_ID, CHAT_ID);

        router.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
    }

    @Test
    @DisplayName("D2.5 TelegramDeliveryException (transient / allow-list / NoOp) → SMS, link untouched")
    void should_sendSmsAndLeaveLink_when_telegramDeliveryFails() {
        linked();
        doThrow(new TelegramDeliveryException("429 retry after 30")).when(telegramMessenger).sendWaiting(CHAT_ID, TEXT);

        router.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
        verify(linkService, never()).markBlocked(any(UUID.class), org.mockito.ArgumentMatchers.anyLong());
        verify(linkService, never()).touchLastSent(any());
        assertThat(count("sms", "transient_fallback")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("D2.5 any other RuntimeException on the Telegram path → SMS")
    void should_sendSms_when_telegramThrowsUnexpectedRuntimeException() {
        linked();
        doThrow(new IllegalArgumentException("text too long")).when(telegramMessenger).sendWaiting(CHAT_ID, TEXT);

        router.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
        assertThat(count("sms", "transient_fallback")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("D2.6 the link lookup throws → SMS, Telegram never called")
    void should_sendSms_when_lookupThrows() {
        when(linkService.findActiveForPhone(PHONE)).thenThrow(new IllegalStateException("pool exhausted"));

        router.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
        verifyNoInteractions(telegramMessenger);
        assertThat(count("sms", "lookup_error_fallback")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("SMS failing after a transient Telegram failure propagates (the caller's retry semantics)")
    void should_propagateSmsFailure_when_smsFailsAfterTelegramTransient() {
        linked();
        doThrow(new TelegramDeliveryException("500")).when(telegramMessenger).sendWaiting(CHAT_ID, TEXT);
        SmsDeliveryException smsFailure = new SmsDeliveryException("turbosms down");
        doThrow(smsFailure).when(smsService).send(PHONE, TEXT);

        assertThatThrownBy(() -> router.deliver(KIND, PHONE, TEXT)).isSameAs(smsFailure);
    }

    @Test
    @DisplayName("audit-fix decision: app.booking.sms.enabled=false → no Telegram attempt, the (no-op) SMS sender only")
    void should_skipTelegram_when_smsGateOff() {
        GuestMessageRouter dark = routerWith(true, false);

        dark.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
        verifyNoInteractions(telegramMessenger, linkService);
        assertThat(count("sms", "sms_gate_off")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("staging allow-list refusal → SMS, counted not_allow_listed (never transient_fallback)")
    void should_countNotAllowListed_when_allowListRefuses() {
        linked();
        doThrow(new TelegramNotAllowListedException("not listed")).when(telegramMessenger).sendWaiting(CHAT_ID, TEXT);

        router.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
        assertThat(count("sms", "not_allow_listed")).isEqualTo(1.0);
        assertThat(count("sms", "transient_fallback")).isZero();
    }

    @Test
    @DisplayName("Telegram-only: gates open + send OK → sendWaiting with the text, true, no SMS, no lookup")
    void should_sendViaGateWithoutSms_when_telegramOnlySucceeds() {

        boolean sent = router.deliverTelegramOnly(CHAT_ID, TEXT);

        assertThat(sent).isTrue();
        verify(telegramMessenger).sendWaiting(CHAT_ID, TEXT);
        verifyNoInteractions(smsService, linkService);
    }

    @Test
    @DisplayName("Telegram-only: any Telegram failure → false, dropped, never an SMS, link untouched")
    void should_dropWithoutSms_when_telegramOnlyFails() {
        doThrow(new TelegramRecipientGoneException("403")).when(telegramMessenger).sendWaiting(CHAT_ID, TEXT);

        boolean sent = router.deliverTelegramOnly(CHAT_ID, TEXT);

        assertThat(sent).isFalse();
        verifyNoInteractions(smsService, linkService);
    }

    @Test
    @DisplayName("Telegram-only: Telegram flag off or booking-SMS gate off → false, nothing sent on any channel")
    void should_sendNothing_when_telegramOnlyGated() {
        GuestMessageRouter flagOff = routerWith(false, true);
        GuestMessageRouter smsGateOff = routerWith(true, false);

        boolean flagOffSent = flagOff.deliverTelegramOnly(CHAT_ID, TEXT);
        boolean gateOffSent = smsGateOff.deliverTelegramOnly(CHAT_ID, TEXT);

        assertThat(flagOffSent).isFalse();
        assertThat(gateOffSent).isFalse();
        verifyNoInteractions(telegramMessenger, smsService, linkService);
    }

    @Test
    @DisplayName("allow-list: only the 3 routed callers (+ the Telegram-only details sender) may depend on the router; Telegram only via router/config")
    void should_confineRouterAndMessenger_when_scanningProductionClasses() {
        JavaClasses production = production();

        noClasses()
                .that().doNotHaveFullyQualifiedName(GuestMessageRouter.class.getName())
                .and().doNotHaveFullyQualifiedName(GuestReminderDispatcher.class.getName())
                .and().doNotHaveFullyQualifiedName(BookingSmsDispatcher.class.getName())
                .and().doNotHaveFullyQualifiedName(ReviewInviteSendJob.class.getName())
                // Phase 433: the post-link booking-details follow-up, via the Telegram-only entry point
                // (deliverTelegramOnly) so the bounded-wait gate stays owned by the router — never sendWaiting.
                .and().doNotHaveFullyQualifiedName(LinkedBookingDetailsSender.class.getName())
                .should().dependOnClassesThat().haveFullyQualifiedName(GuestMessageRouter.class.getName())
                .check(production);
        noClasses()
                .that().doNotHaveFullyQualifiedName(GuestMessageRouter.class.getName())
                .and().doNotHaveFullyQualifiedName(TelegramConfig.class.getName())
                .and().doNotHaveFullyQualifiedName(TELEGRAM_ACCOUNT_DISPATCHER)
                .and().doNotHaveFullyQualifiedName(ACCOUNT_DETAILS_SENDER)
                .and().doNotHaveFullyQualifiedName(GUEST_TO_ACCOUNT_OFFER)
                .and().resideOutsideOfPackage("com.beautica.notification.telegram")
                .should().dependOnClassesThat().haveFullyQualifiedName(TelegramMessenger.class.getName())
                .check(production);
    }

    @Test
    @DisplayName("only the router calls TelegramMessenger#sendWaiting (the bounded-wait gate entry point)")
    void should_confineSendWaitingToRouter_when_scanningProductionClasses() {
        noClasses()
                .that().doNotHaveFullyQualifiedName(GuestMessageRouter.class.getName())
                .and().doNotHaveFullyQualifiedName(TELEGRAM_ACCOUNT_DISPATCHER)
                .and().doNotHaveFullyQualifiedName(ACCOUNT_DETAILS_SENDER)
                .and().doNotHaveFullyQualifiedName(GUEST_TO_ACCOUNT_OFFER)
                .and().resideOutsideOfPackage("com.beautica.notification.telegram")
                .should().callMethodWhere(com.tngtech.archunit.core.domain.JavaCall.Predicates.target(
                        com.tngtech.archunit.core.domain.properties.HasName.Predicates.name("sendWaiting")))
                .check(production());
    }

    @Test
    @DisplayName("Kind.GUEST_PROVIDER_CANCELLATION (the outbox-driven routed kind) is used only by NotificationService")
    void should_referenceRoutedKindOnlyFromNotificationService_when_scanningProductionClasses() {
        noClasses()
                .that().doNotHaveFullyQualifiedName(NotificationService.class.getName())
                .and().doNotHaveFullyQualifiedName(BookingSmsDispatcher.class.getName())
                .and().doNotHaveFullyQualifiedName(BookingSmsDispatcher.Kind.class.getName())
                .should().accessField(BookingSmsDispatcher.Kind.class, "GUEST_PROVIDER_CANCELLATION")
                .check(production());
    }

    @ParameterizedTest
    @EnumSource(GuestMessageKind.class)
    @DisplayName("CLI-135: a placeholder phone gets no SMS, no Telegram and no link lookup, for every kind, and returns normally")
    void should_sendNothingAndReturnNormally_when_phoneIsPlaceholder(GuestMessageKind kind) {
        String placeholderPhone = "+380999999999";

        router.deliver(kind, placeholderPhone, FINAL_TEXTS.get(kind));

        verifyNoInteractions(smsService, telegramMessenger, linkService);
        assertThat(meters.find(GuestMessageRouter.METRIC).counters().stream().mapToDouble(c -> c.count()).sum())
                .as("no routing counter incremented for a suppressed message").isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"+380501111112", "+380501234568", "+441111111111"})
    @DisplayName("CLI-135: near-miss and non-+380 phones are NOT placeholders, so the SMS still goes out")
    void should_stillSendSms_when_phoneIsPlaceholderNearMiss(String nearMissPhone) {
        when(linkService.findActiveForPhone(nearMissPhone)).thenReturn(Optional.empty());

        router.deliver(KIND, nearMissPhone, TEXT);

        verify(smsService).send(nearMissPhone, TEXT);
        verifyNoInteractions(telegramMessenger);
    }

    @Test
    @DisplayName("phase 772: hostile names are defused in the routed Telegram send, the link stays whole")
    void should_defuseTelegramText_when_linkedAndNamesAreHostile() {
        linked();

        router.deliver(KIND, PHONE, HOSTILE_TEXT);

        verify(telegramMessenger).sendWaiting(CHAT_ID, HOSTILE_DEFUSED);
        verifyNoInteractions(smsService);
    }

    @Test
    @DisplayName("phase 772: the Telegram-only send is defused too")
    void should_defuseTelegramText_when_telegramOnlySendsHostileNames() {
        router.deliverTelegramOnly(CHAT_ID, HOSTILE_TEXT);

        verify(telegramMessenger).sendWaiting(CHAT_ID, HOSTILE_DEFUSED);
        verifyNoInteractions(smsService);
    }

    @Test
    @DisplayName("phase 772: not linked → the SMS gets the raw text")
    void should_sendRawSms_when_notLinkedAndNamesAreHostile() {
        when(linkService.findActiveForPhone(PHONE)).thenReturn(Optional.empty());

        router.deliver(KIND, PHONE, HOSTILE_TEXT);

        verify(smsService).send(PHONE, HOSTILE_TEXT);
    }

    @ParameterizedTest
    @ValueSource(classes = {TelegramRecipientGoneException.class, TelegramDeliveryException.class})
    @DisplayName("phase 772: gone or transient Telegram failure → the SMS gets the raw text")
    void should_sendRawSms_when_telegramFailsAndNamesAreHostile(Class<? extends RuntimeException> failure) {
        linked();
        doThrow(mock(failure)).when(telegramMessenger).sendWaiting(CHAT_ID, HOSTILE_DEFUSED);

        router.deliver(KIND, PHONE, HOSTILE_TEXT);

        verify(smsService).send(PHONE, HOSTILE_TEXT);
    }

    @Test
    @DisplayName("phase 772 D30: the page is marked, with the raw text, before both kinds of Telegram send")
    void should_markPageBeforeSending_when_anyTelegramSend() {
        linked();

        router.deliver(KIND, PHONE, HOSTILE_TEXT);
        router.deliverTelegramOnly(CHAT_ID, TEXT);

        InOrder order = inOrder(exposure, telegramMessenger);
        order.verify(exposure).markSentToTelegram(HOSTILE_TEXT);
        order.verify(telegramMessenger).sendWaiting(CHAT_ID, HOSTILE_DEFUSED);
        order.verify(exposure).markSentToTelegram(TEXT);
        order.verify(telegramMessenger).sendWaiting(CHAT_ID, TEXT);
    }

    @Test
    @DisplayName("phase 772 D30: the mark fails → exactly one SMS, nothing to Telegram, transient_fallback")
    void should_sendSmsOnly_when_markFails() {
        linked();
        doThrow(new IllegalStateException("row held")).when(exposure).markSentToTelegram(TEXT);

        router.deliver(KIND, PHONE, TEXT);

        verify(smsService).send(PHONE, TEXT);
        verifyNoInteractions(telegramMessenger);
        assertThat(count("sms", "transient_fallback")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("phase 772 D30: the mark fails → the details message is dropped, never sent or turned into an SMS")
    void should_dropDetails_when_markFails() {
        doThrow(new IllegalStateException("row held")).when(exposure).markSentToTelegram(TEXT);

        boolean sent = router.deliverTelegramOnly(CHAT_ID, TEXT);

        assertThat(sent).isFalse();
        verifyNoInteractions(telegramMessenger, smsService);
    }

    @Test
    @DisplayName("phase 772 ruling 31: an unreadable page address → exactly one SMS, no Telegram, details dropped")
    void should_keepOffTelegram_when_pageAddressUnreadable() {
        linked();
        String text = "Деталі: https://beautica.app/c/abcdefghijklmnopqrst";
        GuestMessageRouter real = new GuestMessageRouter(smsService, telegramMessenger, linkService,
                GuestMessageRouters.telegramProperties(true), GuestMessageRouters.bookingSms(true),
                new GuestPageExposure(mock(BookingRepository.class), mock(PlatformTransactionManager.class)), meters);

        real.deliver(KIND, PHONE, text);
        boolean detailsSent = real.deliverTelegramOnly(CHAT_ID, text);

        assertThat(detailsSent).isFalse();
        verify(smsService).send(PHONE, text);
        verifyNoInteractions(telegramMessenger);
        assertThat(count("sms", "transient_fallback")).isEqualTo(1.0);
    }

    private static JavaClasses production() {
        JavaClasses production = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.beautica");
        assertThat(production.stream().map(c -> c.getSimpleName()))
                .as("non-vacuous: the guarded classes are in the scan")
                .contains("GuestMessageRouter", "TelegramMessenger", "NotificationService", "PhoneOtpService");
        return production;
    }

    private GuestMessageRouter routerWith(boolean telegramEnabled, boolean smsEnabled) {
        return new GuestMessageRouter(smsService, telegramMessenger, linkService,
                GuestMessageRouters.telegramProperties(telegramEnabled), GuestMessageRouters.bookingSms(smsEnabled),
                exposure, meters);
    }

    private void linked() {
        when(linkService.findActiveForPhone(PHONE)).thenReturn(Optional.of(new ActiveLink(LINK_ID, CHAT_ID)));
    }

    private double count(String channel, String reason) {
        return meters.counter(GuestMessageRouter.METRIC, "kind", KIND.token(), "channel", channel, "reason", reason)
                .count();
    }
}
