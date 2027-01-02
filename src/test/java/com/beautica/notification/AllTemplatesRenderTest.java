package com.beautica.notification;

import com.beautica.moderation.ContentReportEmailExpectedCopy;
import com.beautica.moderation.dto.ModerationAction;
import com.beautica.moderation.dto.ModerationActionLink;
import com.beautica.moderation.dto.ReportedContent;
import com.beautica.notification.inapp.push.SecurityNoticeExpectedCopy;
import com.beautica.notification.service.ContactChangeKind;
import com.beautica.notification.service.ReminderKind;
import com.beautica.notification.service.RequestKind;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.thymeleaf.autoconfigure.ThymeleafAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.View;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.view.ThymeleafViewResolver;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static com.beautica.notification.EmailContentExpectedCopy.visible;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 701: renders EVERY file under {@code src/main/resources/templates} through the production engine setup.
 * Thymeleaf 3.1.4+ forbids some expressions and fails only when one is evaluated, so each template has sample data
 * that enters its conditional and loop branches. The list is read from the directory: a new template without samples
 * (or a sample without a template) fails. E-mails go through {@link SpringTemplateEngine#process} like
 * {@code EmailNotificationService}; web pages go through the {@link ThymeleafViewResolver} like the controllers.
 */
@SpringBootTest(
        classes = {ThymeleafAutoConfiguration.class, WebMvcAutoConfiguration.class},
        webEnvironment = SpringBootTest.WebEnvironment.MOCK
)
@DisplayName("Every template renders (phase 701)")
class AllTemplatesRenderTest {

    private static final Path TEMPLATES = Path.of("src/main/resources/templates");
    private static final String SUFFIX = ".html";
    private static final String EMAIL_PREFIX = "email/";
    private static final String ORIGIN = "https://beautica.test";
    private static final String STARTS_AT = "10:00, 20 травня 2026";
    private static final String CLIENT = "Іван Петренко";
    private static final String MASTER = "Оксана";
    private static final String SALON = "Aurora";
    private static final String FIRST = "Манікюр";
    private static final String SECOND = "Педикюр";
    /** The logo fallback of an e-mail rendered without a logo source. */
    private static final String NO_LOGO_SRC = "cid:beauticaLogo";

    private static final Map<String, List<Sample>> SAMPLES = samples();

    @Autowired
    SpringTemplateEngine templateEngine;

    @Autowired
    ThymeleafViewResolver viewResolver;

    @Autowired
    WebApplicationContext context;

    private record Sample(Map<String, Object> variables, List<String> expected, List<String> absent) {

        /** Adds values that must be visible in the rendered output. */
        Sample expecting(String... values) {
            return new Sample(variables, Arrays.asList(values), absent);
        }

        /** Adds the blocks that this variant must not render. */
        Sample without(String... values) {
            return new Sample(variables, expected, Arrays.asList(values));
        }
    }

    @Test
    @DisplayName("templates on disk and sample data match one to one")
    void should_haveSampleDataForExactlyTheTemplatesOnDisk_when_directoryListed() {
        assertThat(SAMPLES.keySet()).containsExactlyInAnyOrderElementsOf(templateNames().toList());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("templateNames")
    @DisplayName("renders with sample data, leaving no unresolved expression")
    void should_renderWithoutUnresolvedExpressions_when_sampleDataGiven(String template) throws Exception {
        List<Sample> samples = SAMPLES.get(template);
        assertThat(samples).as("no sample data for template %s", template).isNotEmpty();

        for (Sample sample : samples) {
            assertThat(sample.expected())
                    .as("a sample of %s expects nothing: %s", template, sample.variables())
                    .isNotEmpty();
            String html = visible(render(template, sample.variables()));

            assertThat(html)
                    .as("%s with %s", template, sample.variables())
                    .doesNotContain("${", "[[", "[(")
                    .doesNotContainPattern("\\sth:[a-z-]+=")
                    .contains(sample.expected());
            sample.absent().forEach(value -> assertThat(html)
                    .as("%s with %s", template, sample.variables())
                    .doesNotContain(value));
        }
    }

    /** Every file, whatever its extension (dot files such as .gitkeep aside): a stray file has no sample and fails. */
    static Stream<String> templateNames() {
        try (Stream<Path> files = Files.walk(TEMPLATES)) {
            return files.filter(Files::isRegularFile)
                    .filter(file -> !file.getFileName().toString().startsWith("."))
                    .map(file -> TEMPLATES.relativize(file).toString().replace('\\', '/'))
                    .map(name -> name.endsWith(SUFFIX) ? name.substring(0, name.length() - SUFFIX.length()) : name)
                    .sorted()
                    .toList()
                    .stream();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private String render(String template, Map<String, Object> variables) throws Exception {
        if (template.startsWith(EMAIL_PREFIX)) {
            Context ctx = new Context();
            ctx.setVariables(variables);
            return templateEngine.process(template, ctx);
        }
        View view = viewResolver.resolveViewName(template, Locale.ROOT);
        assertThat(view).as("view %s", template).isNotNull();
        var request = new MockHttpServletRequest(context.getServletContext());
        var response = new MockHttpServletResponse();
        view.render(variables, request, response);
        return response.getContentAsString(StandardCharsets.UTF_8);
    }

    // ── sample data ──────────────────────────────────────────────────────────

    /** Key/value pairs; a value may be null, which {@code Map.of} would refuse. */
    private static Sample data(Object... pairs) {
        var variables = new LinkedHashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            variables.put((String) pairs[i], pairs[i + 1]);
        }
        return new Sample(variables, List.of(), List.of());
    }

    private static Map<String, List<Sample>> samples() {
        var samples = new LinkedHashMap<String, List<Sample>>();
        webPages(samples);
        bookingEmails(samples);
        accountEmails(samples);
        operatorEmails(samples);
        samples.put("email/content-report", contentReports());
        return samples;
    }

    private static void webPages(Map<String, List<Sample>> samples) {
        String token = UUID.randomUUID().toString();
        String nonce = UUID.randomUUID().toString();
        String portalUrl = CatalogRequestOperatorEmailExpectedCopy.portalUrl(ORIGIN);
        samples.put("catalog-request-retired", List.of(data("portalUrl", portalUrl).expecting(
                CatalogRequestOperatorEmailExpectedCopy.portalHref(ORIGIN),
                CatalogRequestOperatorEmailExpectedCopy.RETIRED_PAGE_HEADING,
                CatalogRequestOperatorEmailExpectedCopy.RETIRED_PAGE_NOTHING_CHANGED,
                CatalogRequestOperatorEmailExpectedCopy.PORTAL_BUTTON)));
        samples.put("moderation-action-confirm", List.of(data("token", token, "nonce", nonce,
                "targetLabel", "sample-target", "actionLabel", "sample-action", "openReports", 7L)
                .expecting("sample-target", "sample-action", ">7<", token, nonce,
                        "action=\"/api/v1/moderation/actions/confirm\"")));
        samples.put("moderation-action-result", List.of(data("heading", "sample-heading", "message", "sample-message")
                .expecting("sample-heading", "sample-message")));
    }

    private static void bookingEmails(Map<String, List<Sample>> samples) {
        var single = ServiceLineExpectedCopy.line(FIRST);
        var two = ServiceLineExpectedCopy.lines(FIRST, SECOND);
        var one = ServiceLineExpectedCopy.lines(FIRST);
        String firstText = ServiceLineExpectedCopy.text(FIRST);
        String secondText = ServiceLineExpectedCopy.text(SECOND);
        String header = ServiceLineExpectedCopy.VISIT_HEADER;

        Sample visit = data("clientName", CLIENT, "masterName", MASTER, "serviceLines", two,
                "serviceLabel", "sample-label", "startsAt", STARTS_AT, "visitHeader", header, "independent", false,
                "comment", "sample-comment", "cancellationNote", "sample-cancel-note",
                "logoSrc", null);
        Sample bare = data("clientName", CLIENT, "masterName", MASTER, "serviceLines", one,
                "serviceLabel", "sample-label", "startsAt", STARTS_AT, "visitHeader", null, "independent", true,
                "comment", null, "cancellationNote", "");

        for (String name : List.of("booking-confirmed", "booking-declined-by-salon-provider", "new-booking",
                "salon-closed")) {
            samples.put(EMAIL_PREFIX + name, List.of(
                    visit.expecting(CLIENT, firstText, secondText, "sample-label", STARTS_AT, header),
                    bare.expecting(CLIENT, firstText, STARTS_AT)));
        }
        samples.put("email/booking-declined", List.of(
                visit.expecting(CLIENT, firstText, secondText, header, "sample-comment"),
                bare.expecting(CLIENT, firstText, STARTS_AT)));
        samples.put("email/booking-cancelled-provider", List.of(
                visit.expecting(MASTER, CLIENT, firstText, secondText, "sample-cancel-note"),
                bare.expecting(MASTER, CLIENT, firstText, STARTS_AT)));
        samples.put("email/master-removed", List.of(
                visit.expecting(EmailContentExpectedCopy.SALON_MASTER_REMOVED_TITLE,
                        EmailContentExpectedCopy.SALON_MASTER_REMOVED_BODY,
                        EmailContentExpectedCopy.SALON_MASTER_REMOVED_LAST_LINE, secondText, header),
                bare.expecting(EmailContentExpectedCopy.INDEPENDENT_REMOVED_TITLE,
                        EmailContentExpectedCopy.INDEPENDENT_REMOVED_BODY,
                        EmailContentExpectedCopy.INDEPENDENT_REMOVED_LAST_LINE, firstText)));

        Sample oneLine = data("clientName", CLIENT, "masterName", MASTER, "salonName", SALON,
                "serviceLine", single, "startsAt", STARTS_AT);
        for (String name : List.of("booking-rescheduled-provider", "booking-rescheduled-by-salon-provider")) {
            samples.put(EMAIL_PREFIX + name, List.of(oneLine.expecting(MASTER, CLIENT, firstText, STARTS_AT)));
        }
        samples.put("email/booking-cancelled-client", List.of(
                oneLine.expecting(CLIENT, MASTER, SALON, firstText, STARTS_AT),
                data("clientName", CLIENT, "masterName", MASTER, "salonName", null, "serviceLine", single,
                        "startsAt", STARTS_AT).expecting(CLIENT, MASTER, firstText)));
        samples.put("email/booking-rescheduled-client", List.of(
                data("selfAction", true, "clientName", CLIENT, "masterName", MASTER, "serviceLine", single,
                        "startsAt", STARTS_AT).expecting(ClientReceiptEmailExpectedCopy.SELF_RESCHEDULE_HEADING,
                        ClientReceiptEmailExpectedCopy.SELF_RESCHEDULE_LEAD, firstText),
                data("selfAction", false, "clientName", CLIENT, "masterName", MASTER, "serviceLine", single,
                        "startsAt", STARTS_AT).expecting(
                        ClientReceiptEmailExpectedCopy.PROVIDER_RESCHEDULE_LEAD, firstText)));
        samples.put("email/booking-reminder", List.of(
                data("dayBefore", true, "clientName", CLIENT, "masterName", MASTER, "salonName", SALON,
                        "serviceLine", single, "startsAt", STARTS_AT, "address", "sample-address",
                        "locationNote", "sample-location-note").expecting(
                        BookingReminderEmailExpectedCopy.heading(ReminderKind.H24),
                        BookingReminderEmailExpectedCopy.leadLine(ReminderKind.H24),
                        SALON, "sample-address", "sample-location-note", firstText),
                data("dayBefore", false, "clientName", CLIENT, "masterName", MASTER, "salonName", null,
                        "serviceLine", single, "startsAt", STARTS_AT, "address", null, "locationNote", null)
                        .expecting(BookingReminderEmailExpectedCopy.heading(ReminderKind.H2),
                                BookingReminderEmailExpectedCopy.leadLine(ReminderKind.H2), firstText)));
        samples.put("email/review-request", List.of(data("clientName", CLIENT, "masterName", MASTER,
                "serviceLine", single, "startsAt", STARTS_AT, "reviewUrl", ORIGIN + "/review/sample")
                .expecting(CLIENT, firstText, "href=\"" + ORIGIN + "/review/sample\"")));
        samples.put("email/closure-reminder", List.of(data("clientName", CLIENT, "serviceLine", single,
                "startsAt", STARTS_AT, "bookingUrl", ORIGIN + "/bookings/sample")
                .expecting(CLIENT, firstText, "href=\"" + ORIGIN + "/bookings/sample\"")));
    }

    private static void accountEmails(Map<String, List<Sample>> samples) {
        samples.put("email/reset-password-otp", List.of(data("code", "493817").expecting("493817")));
        samples.put("email/verify-email", List.of(
                data("notificationEmail", true, "code", "493817", "logoSrc", ORIGIN + "/logo.png").expecting(
                        "493817", ORIGIN + "/logo.png", EmailContentExpectedCopy.NOTIFICATION_CODE_BODY,
                        EmailContentExpectedCopy.NOTIFICATION_CODE_FOOTER),
                data("notificationEmail", false, "code", "493817").expecting(
                        "493817", NO_LOGO_SRC, EmailContentExpectedCopy.REGISTRATION_CODE_BODY,
                        EmailContentExpectedCopy.REGISTRATION_CODE_FOOTER)));
        samples.put("email/contact-changed", Arrays.stream(ContactChangeKind.values())
                .flatMap(kind -> contactChanged(kind).stream())
                .toList());
        var requestSamples = Arrays.stream(RequestKind.values())
                .flatMap(kind -> Stream.of(requestDecision(kind, true, null),
                        requestDecision(kind, false, "sample-reason"), requestDecision(kind, false, null)))
                .toList();
        samples.put("email/request-decision", requestSamples);
    }

    /** Exhaustive on purpose: a new {@link ContactChangeKind} without samples does not compile. */
    private static List<Sample> contactChanged(ContactChangeKind kind) {
        String masked = "sample-masked";
        return switch (kind) {
            case PHONE -> List.of(contactChanged(kind, masked, null).expecting(
                    SecurityNoticeExpectedCopy.PUSH_TITLE_PHONE, SecurityNoticeExpectedCopy.EMAIL_BODY_PHONE, masked));
            case EMAIL -> List.of(
                    contactChanged(kind, masked, null).expecting(SecurityNoticeExpectedCopy.PUSH_TITLE_EMAIL,
                            SecurityNoticeExpectedCopy.EMAIL_BODY_EMAIL, masked),
                    contactChanged(kind, null, null).expecting(
                            SecurityNoticeExpectedCopy.EMAIL_HEADING_EMAIL_REMOVED,
                            SecurityNoticeExpectedCopy.EMAIL_BODY_EMAIL_REMOVED));
            case PASSWORD -> List.of(
                    contactChanged(kind, masked, null).expecting(SecurityNoticeExpectedCopy.PUSH_TITLE_PASSWORD,
                            SecurityNoticeExpectedCopy.EMAIL_BODY_PASSWORD,
                            SecurityNoticeExpectedCopy.EMAIL_BODY_PASSWORD_LINKED_METHODS, masked),
                    contactChanged(kind, null, null).expecting(SecurityNoticeExpectedCopy.PUSH_TITLE_PASSWORD,
                                    SecurityNoticeExpectedCopy.EMAIL_BODY_PASSWORD)
                            .without(SecurityNoticeExpectedCopy.EMAIL_BODY_PASSWORD_LINKED_METHODS));
            case IDENTITY_LINKED -> List.of(contactChanged(kind, masked, "sample-at").expecting(
                    SecurityNoticeExpectedCopy.PUSH_TITLE_IDENTITY_LINKED,
                    SecurityNoticeExpectedCopy.EMAIL_BODY_IDENTITY_LINKED, masked, "(sample-at)"));
            case IDENTITY_UNLINKED -> List.of(contactChanged(kind, masked, null).expecting(
                    SecurityNoticeExpectedCopy.PUSH_TITLE_IDENTITY_UNLINKED,
                    SecurityNoticeExpectedCopy.EMAIL_BODY_IDENTITY_UNLINKED, masked));
            case STEP_UP_LOCKOUT -> List.of(contactChanged(kind, null, null).expecting(
                    SecurityNoticeExpectedCopy.PUSH_TITLE_STEP_UP_LOCKOUT,
                    SecurityNoticeExpectedCopy.PUSH_BODY_STEP_UP_LOCKOUT));
            case TELEGRAM_LINKED -> List.of(contactChanged(kind, null, null).expecting(
                    SecurityNoticeExpectedCopy.PUSH_TITLE_TELEGRAM_LINKED,
                    SecurityNoticeExpectedCopy.EMAIL_BODY_TELEGRAM_LINKED));
        };
    }

    /** The flags as {@code EmailNotificationService#sendContactChangedEmail} sets them. */
    private static Sample contactChanged(ContactChangeKind kind, String masked, String at) {
        return data("phone", kind == ContactChangeKind.PHONE, "password", kind == ContactChangeKind.PASSWORD,
                "identityLinked", kind == ContactChangeKind.IDENTITY_LINKED,
                "identityUnlinked", kind == ContactChangeKind.IDENTITY_UNLINKED,
                "lockout", kind == ContactChangeKind.STEP_UP_LOCKOUT,
                "telegramLinked", kind == ContactChangeKind.TELEGRAM_LINKED, "maskedValue", masked, "atLabel", at);
    }

    private static Sample requestDecision(RequestKind kind, boolean approved, String reason) {
        Sample sample = data("category", kind == RequestKind.CATEGORY_REQUEST, "approved", approved,
                "name", "sample-name", "reason", reason);
        String body = RequestDecisionEmailExpectedCopy.bodyLine(kind, approved, "sample-name");
        return reason == null
                ? sample.expecting(body)
                : sample.expecting(body, RequestDecisionEmailExpectedCopy.reasonLine(reason));
    }

    private static void operatorEmails(Map<String, List<Sample>> samples) {
        String portalUrl = CatalogRequestOperatorEmailExpectedCopy.portalUrl(ORIGIN);
        String href = CatalogRequestOperatorEmailExpectedCopy.portalHref(ORIGIN);
        String footer = CatalogRequestOperatorEmailExpectedCopy.NOTIFICATION_ONLY_FOOTER;
        String requesterId = UUID.randomUUID().toString();
        samples.put("email/category-request", List.of(data("categoryName", "sample-category",
                "displayName", "sample-display", "requesterId", requesterId, "portalUrl", portalUrl)
                .expecting("sample-category", "sample-display", requesterId, href, footer)));
        samples.put("email/service-type-suggestion", List.of(
                data("categoryName", "sample-category", "suggestedName", "sample-suggestion",
                        "description", "sample-description", "requesterId", requesterId, "portalUrl", portalUrl)
                        .expecting("sample-category", "sample-suggestion", "sample-description", href, footer),
                data("categoryName", "sample-category", "suggestedName", "sample-suggestion",
                        "description", null, "requesterId", requesterId, "portalUrl", portalUrl)
                        .expecting(CatalogRequestOperatorEmailExpectedCopy.descriptionRow("—"), requesterId)));
        samples.put("email/support-contact", List.of(
                data("senderEmail", "sender@beautica.test", "senderUserId", requesterId,
                        "subject", "sample-subject", "body", "sample-body")
                        .expecting("sender@beautica.test", requesterId, "sample-subject", "sample-body",
                                EmailContentExpectedCopy.SUPPORT_SUBJECT_ROW_LABEL),
                data("senderEmail", "sender@beautica.test", "senderUserId", requesterId,
                        "subject", " ", "body", "sample-body").expecting("sample-body")
                        .without(EmailContentExpectedCopy.SUPPORT_SUBJECT_ROW_LABEL)));
    }

    private static List<Sample> contentReports() {
        String url = ORIGIN + "/photo.webp";
        var allActions = Arrays.stream(ModerationAction.values())
                .map(action -> new ModerationActionLink(action, ORIGIN + "/actions/" + UUID.randomUUID()))
                .toList();
        var removeOnly = List.of(new ModerationActionLink(ModerationAction.REMOVE, ORIGIN + "/actions/x"));
        String burst = ContentReportEmailExpectedCopy.BURST_BANNER;
        String hidden = ContentReportEmailExpectedCopy.HIDDEN_PENDING_NOTICE;
        String noText = ContentReportEmailExpectedCopy.NO_TEXT;
        String confirm = ContentReportEmailExpectedCopy.PROFILE_CONFIRM_BUTTON;
        return List.of(
                contentReport(ReportedContent.review("sample-review", (short) 3, true), true, "sample-comment",
                        allActions, false)
                        .expecting("★★★☆☆", "sample-review", "sample-comment", burst, hidden,
                                "data-action=\"REMOVE\"", "data-action=\"RESTORE\"", "data-action=\"DISMISS\"")
                        .without(noText, confirm),
                contentReport(ReportedContent.review(null, (short) 5, false), false, null, List.of(), false)
                        .expecting("★★★★★", noText)
                        .without(burst, hidden, confirm),
                contentReport(ReportedContent.photo(url), false, null, removeOnly, false)
                        .expecting("src=\"" + url + "\"")
                        .without(burst, hidden, noText, confirm),
                contentReport(ReportedContent.profile("sample-profile", url, "owner@beautica.test", false), false,
                        null, removeOnly, true)
                        .expecting("sample-profile", "src=\"" + url + "\"", "owner@beautica.test", confirm,
                                "data-block=\"owner-email-unverified\"", "mailto:owner@beautica.test")
                        .without(burst, hidden, noText),
                contentReport(ReportedContent.profile("sample-profile", null, "owner@beautica.test", true), false,
                        null, List.of(), true)
                        .expecting("sample-profile", "owner@beautica.test")
                        .without(burst, hidden, noText, confirm, "data-block=\"owner-email-unverified\""),
                contentReport(ReportedContent.gone(), false, null, List.of(), false)
                        .expecting("data-block=\"gone\"")
                        .without(burst, hidden, noText, confirm));
    }

    private static Sample contentReport(ReportedContent content, boolean burst, String comment,
                                        List<ModerationActionLink> actions, boolean profileTarget) {
        return data("reportId", "sample-report-id", "targetType", "REVIEW", "profileTarget", profileTarget,
                "targetId", "sample-target-id", "reason", "OFFENSIVE", "burst", burst, "content", content,
                "reporterComment", comment, "openReportCount", 2L, "actions", actions);
    }
}
