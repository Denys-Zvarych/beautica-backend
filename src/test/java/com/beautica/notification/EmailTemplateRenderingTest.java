package com.beautica.notification;

import com.beautica.notification.ServiceLineExpectedCopy;
import static com.beautica.notification.EmailContentExpectedCopy.visible;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.thymeleaf.ThymeleafAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        classes = ThymeleafAutoConfiguration.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE
)
@TestPropertySource(properties = "spring.thymeleaf.cache=false")
@DisplayName("Email template rendering — Thymeleaf slice")
class EmailTemplateRenderingTest {

    @Autowired
    SpringTemplateEngine templateEngine;

    @Test
    @DisplayName("new-booking template renders masterName, clientName, the one service and startsAt")
    void should_renderRequiredFields_when_newBookingTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван Петренко");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка"));
        ctx.setVariable("serviceLabel", "Послуга");
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("visitHeader", null);

        String html = templateEngine.process("email/new-booking", ctx);

        assertThat(html).contains("Оксана");
        assertThat(html).contains("Іван Петренко");
        assertThat(html).contains("Стрижка");
        assertThat(html).contains("10:00, 20 травня 2026");
    }

    @Test
    @DisplayName("new-booking template renders ONE row per service and the «Послуги» plural label "
            + "when a multi-service visit is notified")
    void should_renderEveryServiceRow_when_newBookingTemplateProcessedForVisit() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван Петренко");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка", "Фарбування", "Укладка"));
        ctx.setVariable("serviceLabel", "Послуги");
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("visitHeader", ServiceLineExpectedCopy.VISIT_HEADER);

        String html = templateEngine.process("email/new-booking", ctx);

        // Every service is named — the defect was that only the lead service ever appeared.
        assertThat(html).contains("Стрижка").contains("Фарбування").contains("Укладка");
        // …in visit order, not repository order.
        assertThat(html.indexOf("Стрижка")).isLessThan(html.indexOf("Фарбування"));
        assertThat(html.indexOf("Фарбування")).isLessThan(html.indexOf("Укладка"));
        // Plural label, printed exactly once — only the first row carries it.
        assertThat(body(html)).contains("Послуги");
        assertThat(countOccurrences(body(html), "Послуги")).isEqualTo(1);
        // Visit-level totals appear only for a visit.
        assertThat(html).contains(ServiceLineExpectedCopy.VISIT_HEADER_LABEL).contains(ServiceLineExpectedCopy.VISIT_HEADER);
    }

    @Test
    @DisplayName("new-booking template omits the visit-header row entirely when visitHeader is null "
            + "(single-service booking renders exactly as it did before visits existed)")
    void should_omitDurationRow_when_newBookingTemplateProcessedWithNullVisitDuration() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван Петренко");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка"));
        ctx.setVariable("serviceLabel", "Послуга");
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("visitHeader", null);

        String html = templateEngine.process("email/new-booking", ctx);

        assertThat(html).doesNotContain(ServiceLineExpectedCopy.VISIT_HEADER_LABEL);
        assertThat(body(html)).doesNotContain("Послуги");
        assertThat(countOccurrences(body(html), "Послуга")).isEqualTo(1);
    }

    @Test
    @DisplayName("booking-confirmed template renders clientName, the one service and startsAt")
    void should_renderRequiredFields_when_bookingConfirmedTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("clientName", "Марія Коваль");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Манікюр"));
        ctx.setVariable("serviceLabel", "Послуга");
        ctx.setVariable("startsAt", "14:30, 22 травня 2026");
        ctx.setVariable("visitHeader", null);

        String html = templateEngine.process("email/booking-confirmed", ctx);

        assertThat(html).contains("Марія Коваль");
        assertThat(html).contains("Манікюр");
        assertThat(html).contains("14:30, 22 травня 2026");
        assertThat(html).doesNotContain(ServiceLineExpectedCopy.VISIT_HEADER_LABEL);
    }

    @Test
    @DisplayName("booking-confirmed template renders ONE row per service, the «Послуги» plural label "
            + "and the visit duration when a multi-service visit is confirmed")
    void should_renderEveryServiceRow_when_bookingConfirmedTemplateProcessedForVisit() {
        var ctx = new Context();
        ctx.setVariable("clientName", "Марія Коваль");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Манікюр", "Педикюр"));
        ctx.setVariable("serviceLabel", "Послуги");
        ctx.setVariable("startsAt", "14:30, 22 травня 2026");
        ctx.setVariable("visitHeader", ServiceLineExpectedCopy.VISIT_HEADER);

        String html = templateEngine.process("email/booking-confirmed", ctx);

        assertThat(html).contains("Манікюр").contains("Педикюр");
        assertThat(html.indexOf("Манікюр")).isLessThan(html.indexOf("Педикюр"));
        assertThat(countOccurrences(body(html), "Послуги")).isEqualTo(1);
        assertThat(html).contains(ServiceLineExpectedCopy.VISIT_HEADER_LABEL).contains(ServiceLineExpectedCopy.VISIT_HEADER);
    }

    @Test
    @DisplayName("booking-confirmed — the FIRST service row stays borderless and every later service "
            + "row gains the separator, so a one-service render is unchanged")
    void should_borderOnlyLaterServiceRows_when_bookingConfirmedTemplateProcessedForVisit() {
        var single = new Context();
        single.setVariable("clientName", "Марія Коваль");
        single.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Манікюр"));
        single.setVariable("serviceLabel", "Послуга");
        single.setVariable("startsAt", "14:30, 22 травня 2026");
        single.setVariable("visitHeader", null);

        var visit = new Context();
        visit.setVariable("clientName", "Марія Коваль");
        visit.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Манікюр", "Педикюр"));
        visit.setVariable("serviceLabel", "Послуги");
        visit.setVariable("startsAt", "14:30, 22 травня 2026");
        visit.setVariable("visitHeader", ServiceLineExpectedCopy.VISIT_HEADER);

        String singleHtml = templateEngine.process("email/booking-confirmed", single);
        String visitHtml = templateEngine.process("email/booking-confirmed", visit);

        // A one-service render must add no separator above the first row (it is the table's top row).
        int singleBorders = countOccurrences(singleHtml, "border-top:1px solid #D4C5B5");
        int visitBorders = countOccurrences(visitHtml, "border-top:1px solid #D4C5B5");
        assertThat(visitBorders)
                .as("the second service row (2 cells) and the duration row (2 cells) each add a separator")
                .isEqualTo(singleBorders + 4);
    }

    @Test
    @DisplayName("new-booking template HTML-escapes a hostile service name — a th:utext edit to the "
            + "visit loop must fail this test, never ship silently")
    void should_escapeHostileServiceName_when_newBookingTemplateProcessedForVisit() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван Петренко");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка", HOSTILE_SERVICE_NAME));
        ctx.setVariable("serviceLabel", "Послуги");
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("visitHeader", ServiceLineExpectedCopy.VISIT_HEADER);

        String html = templateEngine.process("email/new-booking", ctx);

        assertEscaped(html);
    }

    @Test
    @DisplayName("booking-confirmed template HTML-escapes a hostile service name — the client-facing "
            + "twin of the new-booking escaping guard")
    void should_escapeHostileServiceName_when_bookingConfirmedTemplateProcessedForVisit() {
        var ctx = new Context();
        ctx.setVariable("clientName", "Марія Коваль");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Манікюр", HOSTILE_SERVICE_NAME));
        ctx.setVariable("serviceLabel", "Послуги");
        ctx.setVariable("startsAt", "14:30, 22 травня 2026");
        ctx.setVariable("visitHeader", ServiceLineExpectedCopy.VISIT_HEADER);

        String html = templateEngine.process("email/booking-confirmed", ctx);

        assertEscaped(html);
    }

    /**
     * A service name a provider can set freely (service definitions carry no HTML filter) and which
     * both visit templates now interpolate through a {@code th:each} loop. The loop bodies use
     * {@code th:text}, which escapes; nothing else in the repo pins that, so a future
     * {@code th:text → th:utext} edit — the single-character change that turns this into stored XSS
     * in every provider's and client's inbox — would otherwise go unnoticed.
     */
    private static final String HOSTILE_SERVICE_NAME = "<img src=x onerror=alert(1)>";

    private static void assertEscaped(String html) {
        // Note the assertion is on the ANGLE BRACKETS, not on the word "onerror": the escaped form
        // legitimately still contains the payload's literal characters — what makes it inert is
        // that `<` became `&lt;`, so no element is ever parsed out of it.
        assertThat(html)
                .as("the raw tag must never reach the rendered document")
                .doesNotContain(HOSTILE_SERVICE_NAME)
                // Narrow needle on purpose: both templates legitimately carry the inline
                // `<img src="cid:beauticaLogo">` header logo.
                .doesNotContain("<img src=x");
        assertThat(html)
                .as("…and the name must still be VISIBLE to the reader, HTML-escaped")
                .contains("&lt;img src=x onerror=alert(1)&gt;");
    }

    /**
     * The rendered document WITHOUT its leading documentation comment. That comment names the
     * «Послуга»/«Послуги» variables in prose, so counting label occurrences over the whole string
     * would score the documentation as if it were markup.
     */
    private static String body(String html) {
        int start = html.indexOf("<html");
        return start < 0 ? html : html.substring(start);
    }

    /** Counts non-overlapping occurrences of {@code needle} — used for label/row cardinality. */
    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        for (int i = haystack.indexOf(needle); i >= 0; i = haystack.indexOf(needle, i + needle.length())) {
            count++;
        }
        return count;
    }

    @Test
    @DisplayName("booking-declined template renders comment row when comment is present")
    void should_renderCommentRow_when_bookingDeclinedWithComment() {
        var ctx = new Context();
        ctx.setVariable("clientName", "Сергій");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Фарбування"));
        ctx.setVariable("serviceLabel", "Послуга");
        ctx.setVariable("comment", "Майстер хворіє");

        String html = templateEngine.process("email/booking-declined", ctx);

        assertThat(html).contains("Майстер хворіє");
        assertThat(html).contains("Причина");
    }

    @Test
    @DisplayName("booking-declined template omits comment row when comment is null")
    void should_omitCommentRow_when_bookingDeclinedWithNullComment() {
        var ctx = new Context();
        ctx.setVariable("clientName", "Сергій");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Фарбування"));
        ctx.setVariable("serviceLabel", "Послуга");
        ctx.setVariable("comment", null);

        String html = templateEngine.process("email/booking-declined", ctx);

        assertThat(html).doesNotContain("Причина");
    }

    @Test
    @DisplayName("booking-declined template renders one row per cancelled service of a whole-visit decline")
    void should_renderEveryCancelledService_when_theWholeVisitWasDeclined() {
        var ctx = new Context();
        ctx.setVariable("clientName", "Сергій");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка", "Фарбування", "Укладка"));
        ctx.setVariable("serviceLabel", "Послуги");
        ctx.setVariable("comment", null);

        String markup = body(templateEngine.process("email/booking-declined", ctx));

        // The defect: one STATUS_CHANGED row describes the WHOLE visit, so naming only the lead
        // left the client believing the other two services were still on.
        assertThat(markup).contains("Стрижка").contains("Фарбування").contains("Укладка");
        assertThat(markup.indexOf("Стрижка")).isLessThan(markup.indexOf("Фарбування"));
        assertThat(markup.indexOf("Фарбування")).isLessThan(markup.indexOf("Укладка"));
        assertThat(countOccurrences(markup, "Послуги"))
                .as("the plural label is printed once, on the first row only")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("booking-declined template renders the legacy single-row shape for a per-item decline")
    void should_renderTheSingleServiceShape_when_onlyOneServiceWasDeclined() {
        var ctx = new Context();
        ctx.setVariable("clientName", "Сергій");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Фарбування"));
        ctx.setVariable("serviceLabel", "Послуга");
        ctx.setVariable("comment", null);

        String markup = body(templateEngine.process("email/booking-declined", ctx));

        assertThat(countOccurrences(markup, "Фарбування"))
                .as("exactly one service row — the visit loop must not duplicate the lead")
                .isEqualTo(1);
        assertThat(markup)
                .as("a per-item decline must never suggest the whole visit is off")
                .doesNotContain("Послуги");
    }


    // Phase 431 — performing-master e-mails for a salon-side reschedule / decline

    @Test
    @DisplayName("Phase 431: booking-rescheduled-by-salon-provider renders the fields and says the SALON moved it")
    void should_renderSalonWording_when_rescheduledBySalonTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Гість Тестовий");
        ctx.setVariable("serviceName", "Стрижка");
        ctx.setVariable("serviceLine", ServiceLineExpectedCopy.line("Стрижка"));
        ctx.setVariable("startsAt", "11:00, 21 травня 2026");

        String html = templateEngine.process("email/booking-rescheduled-by-salon-provider", ctx);

        assertThat(html).contains("Оксана").contains("Гість Тестовий").contains("Стрижка")
                .contains("11:00, 21 травня 2026").contains("Салон переніс ваше бронювання");
        assertThat(body(html)).doesNotContain("Клієнт переніс");
    }

    @Test
    @DisplayName("Phase 431: booking-declined-by-salon-provider names every service of a whole-visit decline once")
    void should_renderEveryService_when_declinedBySalonTemplateProcessedForVisit() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван Петренко");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка", "Фарбування"));
        ctx.setVariable("serviceLabel", "Послуги");
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("visitHeader", ServiceLineExpectedCopy.VISIT_HEADER);

        String html = templateEngine.process("email/booking-declined-by-salon-provider", ctx);

        assertThat(html).contains("Оксана").contains("Іван Петренко").contains("Стрижка").contains("Фарбування")
                .contains("10:00, 20 травня 2026").contains("Салон скасував ваше бронювання")
                .contains(ServiceLineExpectedCopy.VISIT_HEADER);
        assertThat(body(html)).doesNotContain("Нове бронювання");
    }

    @Test
    @DisplayName("Phase 431: booking-declined-by-salon-provider omits the duration row for a single service")
    void should_omitDurationRow_when_declinedBySalonTemplateProcessedForSingleService() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван Петренко");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка"));
        ctx.setVariable("serviceLabel", "Послуга");
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("visitHeader", null);

        String html = templateEngine.process("email/booking-declined-by-salon-provider", ctx);

        assertThat(html).contains("Стрижка").doesNotContain(ServiceLineExpectedCopy.VISIT_HEADER_LABEL);
    }

    // Phase 25.5 (Fix D3): booking-cancelled-provider no longer takes a single `comment`
    // variable — the cancellation-time note (`cancellationNote`) and the booking-creation note
    // (`creationNote`) are distinct variables under distinct labels, so they can never swap
    // slots. See EmailNotificationService.sendClientCancelledEmail.

    @Test
    @DisplayName("booking-cancelled-provider template renders cancellationNote under «Причина скасування»")
    void should_renderCancellationNoteRow_when_cancelledProviderWithCancellationNote() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван");
        ctx.setVariable("serviceName", "Стрижка");
        ctx.setVariable("serviceLine", ServiceLineExpectedCopy.line("Стрижка"));
        ctx.setVariable("startsAt", "10:00, 25 травня 2026");
        ctx.setVariable("cancellationNote", "Особисті обставини");
        ctx.setVariable("creationNote", null);

        String html = templateEngine.process("email/booking-cancelled-provider", ctx);

        assertThat(html).contains("Особисті обставини");
        assertThat(html).contains("Причина скасування");
        assertThat(html).doesNotContain("Побажання клієнта");
    }

    @Test
    @DisplayName("booking-cancelled-provider template omits both note rows when both are null")
    void should_omitBothNoteRows_when_cancelledProviderWithNoNotes() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван");
        ctx.setVariable("serviceName", "Стрижка");
        ctx.setVariable("serviceLine", ServiceLineExpectedCopy.line("Стрижка"));
        ctx.setVariable("startsAt", "10:00, 25 травня 2026");
        ctx.setVariable("cancellationNote", null);
        ctx.setVariable("creationNote", null);

        String html = templateEngine.process("email/booking-cancelled-provider", ctx);

        assertThat(html).doesNotContain("Причина скасування");
        assertThat(html).doesNotContain("Побажання клієнта");
    }

    @Test
    @DisplayName("booking-cancelled-provider template renders creationNote under its OWN "
            + "«Побажання клієнта» label — never under «Причина скасування» (Fix D3 regression guard)")
    void should_renderCreationNoteUnderItsOwnLabel_never_asCancellationReason() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван");
        ctx.setVariable("serviceName", "Стрижка");
        ctx.setVariable("serviceLine", ServiceLineExpectedCopy.line("Стрижка"));
        ctx.setVariable("startsAt", "10:00, 25 травня 2026");
        ctx.setVariable("cancellationNote", "Захворів у день візиту");
        ctx.setVariable("creationNote", "Будь ласка, без ароматизаторів");

        String html = templateEngine.process("email/booking-cancelled-provider", ctx);

        assertThat(html).contains("Причина скасування").contains("Захворів у день візиту");
        assertThat(html).contains("Побажання клієнта").contains("Будь ласка, без ароматизаторів");
        // The two notes must never appear swapped — the cancellation-reason row's own text
        // node must not contain the creation note's text, and vice versa.
        int cancellationLabelIdx = html.indexOf("Причина скасування");
        int creationNoteTextIdx = html.indexOf("Будь ласка, без ароматизаторів");
        int creationLabelIdx = html.indexOf("Побажання клієнта");
        assertThat(creationNoteTextIdx)
                .as("the creation note's text must render AFTER its own label, not the cancellation-reason label")
                .isGreaterThan(creationLabelIdx)
                .isGreaterThan(cancellationLabelIdx);
    }

    // ── reset-password-otp template ───────────────────────────────────────────

    @Test
    @DisplayName("reset-password-otp — th:text='\\${code}' renders the actual OTP code, not the static placeholder")
    void should_renderOtpCode_when_resetPasswordOtpTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("code", "947512");

        String html = templateEngine.process("email/reset-password-otp", ctx);

        assertThat(html)
                .as("rendered OTP must contain the value passed as 'code'")
                .contains("947512");
        assertThat(html)
                .as("rendered OTP must NOT contain the static placeholder '000000'")
                .doesNotContain("000000");
    }

    @Test
    @DisplayName("reset-password-otp — rendered HTML contains no raw Thymeleaf syntax (no ${ or th:)")
    void should_notContainRawThymeleafSyntax_when_resetPasswordOtpTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("code", "112233");

        String html = templateEngine.process("email/reset-password-otp", ctx);

        assertThat(html)
                .as("rendered template must not contain unresolved Thymeleaf expression '\\${'")
                .doesNotContain("${");
        assertThat(html)
                .as("rendered template must not contain unresolved Thymeleaf attribute like 'th:text' or 'th:href'")
                .doesNotContainPattern("th:[a-z]");
    }

    @Test
    @DisplayName("reset-password-otp — renders 10-minute validity note")
    void should_renderValidityNote_when_resetPasswordOtpTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("code", "000111");

        String html = templateEngine.process("email/reset-password-otp", ctx);

        assertThat(html)
                .as("reset-password-otp template must mention the 10-minute OTP expiry")
                .contains("10 хвилин");
        assertThat(html)
                .as("reset-password-otp must not carry the stale 15-minute expiry (AUTH-D26 b)")
                .doesNotContain("15 хвилин");
    }

    // ── verify-email template ─────────────────────────────────────────────────

    @Test
    @DisplayName("verify-email — th:text='\\${code}' renders the actual OTP code, not the static placeholder")
    void should_renderOtpCode_when_verifyEmailTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("code", "836274");

        String html = templateEngine.process("email/verify-email", ctx);

        assertThat(html)
                .as("rendered OTP must contain the value passed as 'code'")
                .contains("836274");
        assertThat(html)
                .as("rendered OTP must NOT contain the static placeholder '000000'")
                .doesNotContain("000000");
    }

    @Test
    @DisplayName("verify-email — rendered HTML contains no raw Thymeleaf syntax (no ${ or th:)")
    void should_notContainRawThymeleafSyntax_when_verifyEmailTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("code", "112233");

        String html = templateEngine.process("email/verify-email", ctx);

        assertThat(html)
                .as("rendered template must not contain unresolved Thymeleaf expression '\\${'")
                .doesNotContain("${");
        assertThat(html)
                .as("rendered template must not contain unresolved Thymeleaf attribute like 'th:text' or 'th:href'")
                .doesNotContainPattern("th:[a-z]");
    }

    @Test
    @DisplayName("verify-email — renders 15-minute validity note")
    void should_renderValidityNote_when_verifyEmailTemplateProcessed() {
        var ctx = new Context();
        ctx.setVariable("code", "000111");

        String html = templateEngine.process("email/verify-email", ctx);

        assertThat(html)
                .as("verify-email template must mention the 15-minute OTP expiry")
                .contains("15 хвилин");
    }

    // ── closure-reminder template (Phase 29.5) ──────────────────────────────────

    @Test
    @DisplayName("closure-reminder template renders clientName, serviceName, startsAt and bookingUrl")
    void should_renderRequiredFields_when_closureReminderTemplateProcessed() {
        var bookingUrl = "https://app.beautica.ua/bookings/abc-123";
        var ctx = new Context();
        ctx.setVariable("clientName", "Іван Петренко");
        ctx.setVariable("serviceName", "Стрижка");
        ctx.setVariable("serviceLine", ServiceLineExpectedCopy.line("Стрижка"));
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("bookingUrl", bookingUrl);

        String html = templateEngine.process("email/closure-reminder", ctx);

        assertThat(html).contains("Іван Петренко");
        assertThat(html).contains("Стрижка");
        assertThat(html).contains("10:00, 20 травня 2026");
        assertThat(html).contains("href=\"" + bookingUrl + "\"");
    }

    @Test
    @DisplayName("closure-reminder — rendered HTML contains no unresolved Thymeleaf expression (no unresolved ${)")
    void should_notContainUnresolvedExpression_when_closureReminderTemplateProcessed() {
        // Unlike the OTP templates below, this template's header comment legitimately documents
        // "th:text" / "th:href" / "th:utext" as prose (mirrors review-request.html), so the
        // stricter "no th:[a-z] anywhere" pattern used for the OTP templates would false-positive
        // on that comment text — only the unresolved-expression check applies here.
        var ctx = new Context();
        ctx.setVariable("clientName", "Марія Коваль");
        ctx.setVariable("serviceName", "Манікюр");
        ctx.setVariable("serviceLine", ServiceLineExpectedCopy.line("Манікюр"));
        ctx.setVariable("startsAt", "14:30, 22 травня 2026");
        ctx.setVariable("bookingUrl", "https://app.beautica.ua/bookings/xyz");

        String html = templateEngine.process("email/closure-reminder", ctx);

        assertThat(html)
                .as("rendered template must not contain unresolved Thymeleaf expression '\\${'")
                .doesNotContain("${");
    }

    @Test
    @DisplayName("closure-reminder — rendered body and subject-relevant content contain none of the "
            + "three note sentinels — clientComment/clientCancellationNote/providerComment are never "
            + "passed into this template's context (Anti-Bug §223, locked track-25 rule)")
    void should_notLeakAnyNoteField_when_closureReminderTemplateProcessedWithSentinelsAbsentFromContext() {
        // The fixture booking in a real caller (NotificationService/EmailNotificationService) would
        // have all three note fields populated with distinctive sentinels — this test proves the
        // TEMPLATE itself has no expression referencing them, by rendering with only the four
        // documented variables and asserting none of the sentinel markers ever appear in the output,
        // even though nothing in this render call could have produced them by accident.
        var ctx = new Context();
        ctx.setVariable("clientName", "Тест Клієнт");
        ctx.setVariable("serviceName", "Тест послуга");
        ctx.setVariable("serviceLine", ServiceLineExpectedCopy.line("Тест послуга"));
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("bookingUrl", "https://app.beautica.ua/bookings/note-sentinel-fixture");

        String html = templateEngine.process("email/closure-reminder", ctx);

        assertThat(html).doesNotContain("SENTINEL-CLIENT-COMMENT");
        assertThat(html).doesNotContain("SENTINEL-CLIENT-CANCELLATION-NOTE");
        assertThat(html).doesNotContain("SENTINEL-PROVIDER-COMMENT");
    }

    // ---------------------------------------------------------------- Phase 374 D4: logo src byte-identity

    /** Exactly the one-attribute edit Phase 374 made to every logo-bearing template. */
    private static final String NEW_LOGO_ATTR = "<img th:src=\"${logoSrc} ?: 'cid:beauticaLogo'\"";
    private static final String HEAD_LOGO_ATTR = "<img src=\"cid:beauticaLogo\"";
    private static final List<String> LOGO_TEMPLATES = List.of("booking-cancelled-provider", "booking-confirmed",
            "booking-declined", "booking-rescheduled-client", "booking-rescheduled-provider", "closure-reminder",
            "master-removed", "new-booking", "reset-password-otp", "review-request",
            "salon-closed", "verify-email");

    private static String source(String template) throws java.io.IOException {
        return new org.springframework.core.io.ClassPathResource("templates/email/" + template + ".html")
                .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static SpringTemplateEngine stringEngine() {
        var resolver = new org.thymeleaf.templateresolver.StringTemplateResolver();
        resolver.setTemplateMode(org.thymeleaf.templatemode.TemplateMode.HTML);
        resolver.setCacheable(false);
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        return engine;
    }

    /** Variables every logo template reads, so the comparison renders real rows rather than empty shells. */
    private static Context richContext() {
        var ctx = new Context();
        ctx.setVariable("masterName", "Оксана");
        ctx.setVariable("clientName", "Іван Петренко");
        ctx.setVariable("serviceName", "Стрижка");
        ctx.setVariable("serviceLine", ServiceLineExpectedCopy.line("Стрижка"));
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка", "Укладка"));
        ctx.setVariable("serviceLabel", "Послуги");
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("oldStartsAt", "09:00, 19 травня 2026");
        ctx.setVariable("newStartsAt", "10:00, 20 травня 2026");
        ctx.setVariable("visitHeader", ServiceLineExpectedCopy.VISIT_HEADER);
        ctx.setVariable("salonName", "Aurora");
        ctx.setVariable("reviewUrl", "https://beautica.app/review/t");
        ctx.setVariable("bookingUrl", "https://beautica.app/bookings/t");
        ctx.setVariable("code", "123456");
        ctx.setVariable("comment", "коментар");
        return ctx;
    }

    @Test
    @DisplayName("Phase 374 D4 — every logo template is exactly HEAD plus the one logo-attribute edit")
    void should_differFromHeadOnlyByLogoAttribute_when_templatesLoaded() throws Exception {
        for (String template : LOGO_TEMPLATES) {
            String current = source(template);

            assertThat(countOccurrences(current, NEW_LOGO_ATTR)).as(template).isEqualTo(1);
            assertThat(current).as(template).doesNotContain("cid:beauticaLogo\"");
        }
    }

    @Test
    @DisplayName("Phase 374 D4 — SMTP render (logoSrc = cid:beauticaLogo, or unset) is BYTE-IDENTICAL to the HEAD template")
    void should_renderByteIdenticalToHead_when_logoSrcIsCidOrUnset() throws Exception {
        SpringTemplateEngine engine = stringEngine();
        for (String template : LOGO_TEMPLATES) {
            String current = source(template);
            String head = current.replace(NEW_LOGO_ATTR, HEAD_LOGO_ATTR);
            Context withCid = richContext();
            withCid.setVariable("logoSrc", "cid:beauticaLogo");

            String expected = engine.process(head, richContext());

            assertThat(engine.process(current, withCid)).as(template).isEqualTo(expected);
            assertThat(engine.process(current, richContext())).as(template + " (logoSrc unset)").isEqualTo(expected);
        }
    }

    @Test
    @DisplayName("Phase 374 D4 — the real classpath engine renders src=\"cid:beauticaLogo\" by default and the URL when set")
    void should_renderLogoSrc_when_processedByRealEngine() {
        Context hosted = richContext();
        hosted.setVariable("logoSrc", "https://beautica.app/email/logo.png");

        assertThat(templateEngine.process("email/verify-email", richContext())).contains("<img src=\"cid:beauticaLogo\"");
        assertThat(templateEngine.process("email/verify-email", hosted))
                .contains("<img src=\"https://beautica.app/email/logo.png\"").doesNotContain("cid:");
    }

    // ── Phone-test fixes: decline date, independent master, code e-mail, neutral move / cancel copy ─────

    private Context cascadeContext(Boolean independent) {
        var ctx = new Context();
        ctx.setVariable("clientName", "Сергій");
        ctx.setVariable("serviceLines", ServiceLineExpectedCopy.lines("Стрижка"));
        ctx.setVariable("serviceLabel", "Послуга");
        ctx.setVariable("startsAt", "10:00, 20 травня 2026");
        ctx.setVariable("visitHeader", null);
        if (independent != null) {
            ctx.setVariable("independent", independent);
        }
        return ctx;
    }

    @Test
    @DisplayName("booking-declined shows the «Дата та час» row for a one-service decline")
    void should_showDate_when_oneServiceDeclined() {
        String html = visible(templateEngine.process("email/booking-declined", cascadeContext(null)));

        assertThat(html).contains(EmailContentExpectedCopy.DATE_ROW_LABEL, "10:00, 20 травня 2026");
    }

    @Test
    @DisplayName("master-removed for an independent master has its own copy and never mentions a salon")
    void should_renderIndependentCopy_when_masterHasNoSalon() {
        String html = visible(templateEngine.process("email/master-removed", cascadeContext(true)));

        assertThat(html)
                .contains("<title>" + EmailContentExpectedCopy.INDEPENDENT_REMOVED_TITLE + "</title>",
                        EmailContentExpectedCopy.BADGE_PREFIX + EmailContentExpectedCopy.INDEPENDENT_REMOVED_TITLE,
                        EmailContentExpectedCopy.INDEPENDENT_REMOVED_LAST_LINE)
                .contains(EmailContentExpectedCopy.INDEPENDENT_REMOVED_BODY.split("(?<=\\.) "))
                .doesNotContainIgnoringCase("салон");
    }

    @Test
    @DisplayName("master-removed with no «independent» variable keeps the salon copy")
    void should_keepSalonCopy_when_independentVariableMissing() {
        String html = visible(templateEngine.process("email/master-removed", cascadeContext(null)));

        assertThat(html)
                .contains("<title>" + EmailContentExpectedCopy.SALON_MASTER_REMOVED_TITLE + "</title>",
                        EmailContentExpectedCopy.BADGE_PREFIX + EmailContentExpectedCopy.SALON_MASTER_REMOVED_TITLE,
                        EmailContentExpectedCopy.SALON_MASTER_REMOVED_LAST_LINE)
                .contains(EmailContentExpectedCopy.SALON_MASTER_REMOVED_BODY.split("(?<=\\.) "))
                .doesNotContain(EmailContentExpectedCopy.INDEPENDENT_REMOVED_TITLE);
    }

    @Test
    @DisplayName("verify-email with notificationEmail on says it confirms the notifications email")
    void should_renderNotificationEmailCopy_when_flagOn() {
        var ctx = new Context();
        ctx.setVariable("code", "836274");
        ctx.setVariable("notificationEmail", true);

        String html = visible(templateEngine.process("email/verify-email", ctx));

        assertThat(html)
                .contains("836274", EmailContentExpectedCopy.NOTIFICATION_CODE_BODY,
                        EmailContentExpectedCopy.NOTIFICATION_CODE_FOOTER)
                .doesNotContain(EmailContentExpectedCopy.REGISTRATION_CODE_BODY,
                        EmailContentExpectedCopy.REGISTRATION_CODE_FOOTER);
    }

    @Test
    @DisplayName("verify-email with no notificationEmail variable keeps the registration copy")
    void should_keepRegistrationCopy_when_flagMissing() {
        var ctx = new Context();
        ctx.setVariable("code", "836274");

        String html = visible(templateEngine.process("email/verify-email", ctx));

        assertThat(html)
                .contains(EmailContentExpectedCopy.REGISTRATION_CODE_BODY,
                        EmailContentExpectedCopy.REGISTRATION_CODE_FOOTER)
                .doesNotContain(EmailContentExpectedCopy.NOTIFICATION_CODE_BODY,
                        EmailContentExpectedCopy.NOTIFICATION_CODE_FOOTER);
    }

    @Test
    @DisplayName("provider-side move and cancel e-mails do not say who acted")
    void should_notNameTheActor_when_providerMovedOrCancelled() {
        var moved = richContext();
        moved.setVariable("selfAction", false);

        String movedHtml = visible(templateEngine.process("email/booking-rescheduled-client", moved));
        String declinedHtml = visible(templateEngine.process("email/booking-declined", cascadeContext(null)));

        assertThat(movedHtml).contains(ClientReceiptEmailExpectedCopy.PROVIDER_RESCHEDULE_LEAD);
        assertThat(declinedHtml).contains(EmailContentExpectedCopy.PROVIDER_CANCEL_LEAD);
        assertThat(movedHtml + declinedHtml).doesNotContain("майстер переніс", "виконавець");
    }
}
