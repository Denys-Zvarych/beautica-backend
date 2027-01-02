package com.beautica.auth.registration;

import com.beautica.auth.appcheck.AppCheckGuard;
import com.beautica.auth.appcheck.AppCheckProofTestSupport;
import com.beautica.auth.appcheck.AppCheckTestTokens;
import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.TimeZones;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 796 D3 — prod's sign-up switches ON TOGETHER (App Check ENFORCE, phone registration, verified phone), each of
 * which is otherwise tested alone: register by phone, sign in, first booking. The journey runs with the terms switch
 * unset and on (one Spring context each), so prod's real value of it does not matter. Every switch is first shown to
 * be live, so a renamed property cannot turn this into a flags-off journey.
 */
@DisplayName("Prod's sign-up switches together: register by phone, sign in, first booking (796 D3)")
class ProdFlagsJourneyIT {

    @Nested
    @DisplayName("terms consent not required (prod default)")
    class TermsNotRequired extends Journey {

        @Test
        @DisplayName("a new client registers by phone, signs in and books")
        void should_bookFirstVisit_when_prodFlagsOnAndTermsNotRequired() throws Exception {
            registerSignInAndBook();
        }
    }

    @Nested
    @TestPropertySource(properties = "app.auth.require-terms-consent=true")
    @DisplayName("terms consent required")
    class TermsRequired extends Journey {

        @Test
        @DisplayName("without consent the account is refused; with it the client registers, signs in and books")
        void should_bookFirstVisit_when_prodFlagsOnAndTermsRequired() throws Exception {
            String phone = newPhone();
            ResponseEntity<String> withoutConsent = post(REGISTER_URL, clientBody(ticketWithAppCheck(phone)));
            assertThat(withoutConsent.getStatusCode()).as("terms switch is live, body: %s", withoutConsent.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);

            registerSignInAndBook();
        }
    }

    @TestPropertySource(properties = {
            "app.auth.require-phone-registration=true",
            "app.auth.require-verified-phone=true",
            "app.auth.app-check.mode=ENFORCE",
            "app.auth.app-check.project-number=" + AppCheckTestTokens.PROJECT_NUMBER,
            "app.auth.app-check.app-ids=" + AppCheckTestTokens.APP_ID})
    abstract static class Journey extends AbstractPhoneIdentityIT {

        protected static final String REGISTER_URL = "/api/v1/auth/register";
        private static final String BOOKINGS_URL = "/api/v1/bookings";
        private static final String JWKS_PATH = "/v1/jwks";
        private static final WireMockServer JWKS = startJwksStub();

        @Autowired
        private PasswordEncoder passwordEncoder;

        private static WireMockServer startJwksStub() {
            WireMockServer server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
            server.start();
            server.stubFor(get(urlEqualTo(JWKS_PATH)).willReturn(aResponse().withStatus(200)
                    .withHeader("Content-Type", "application/json").withBody(AppCheckTestTokens.jwksJson())));
            return server;
        }

        @DynamicPropertySource
        static void jwksUrl(DynamicPropertyRegistry registry) {
            registry.add("app.auth.app-check.jwks-url", () -> "http://localhost:" + JWKS.port() + JWKS_PATH);
        }

        /** Prod has long seen a good token, so the check blocks (phase 793). */
        @BeforeEach
        void startProven() {
            AppCheckProofTestSupport.prove(jdbcTemplate, appCheckProofs);
        }

        /** The code send as the app does it: refused without App Check, sent with it; then code -> ticket. */
        protected String ticketWithAppCheck(String phone) {
            assertThat(sendCode(phone).getStatusCode()).as("App Check ENFORCE is live")
                    .isEqualTo(HttpStatus.FORBIDDEN);
            HttpHeaders headers = new HttpHeaders();
            headers.set(AppCheckGuard.HEADER,
                    AppCheckTestTokens.token(Instant.now(), b -> b.id(UUID.randomUUID().toString())));
            ResponseEntity<String> sent = post(SEND_URL, Map.of("phone", phone), headers);
            assertThat(sent.getStatusCode()).as("send body: %s", sent.getBody()).isEqualTo(HttpStatus.OK);
            ResponseEntity<String> verified = verifyCode(phone, lastCodeSentTo(phone));
            assertThat(verified.getStatusCode()).as("verify body: %s", verified.getBody()).isEqualTo(HttpStatus.OK);
            return json(verified).at("/data/registrationTicket").asText();
        }

        protected Map<String, Object> clientBody(String ticket) {
            Map<String, Object> body = new HashMap<>();
            body.put("registrationTicket", ticket);
            body.put("password", PASSWORD);
            body.put("firstName", "Олена");
            body.put("role", "CLIENT");
            return body;
        }

        private void assertOldRegistrationAndUnverifiedBookingRefused() {
            ResponseEntity<String> byEmail = post(REGISTER_URL, consent(Map.of("email", newEmail(),
                    "password", PASSWORD, "firstName", "Олена", "lastName", "Тест",
                    "phoneNumber", newPhone(), "role", "CLIENT")));
            assertThat(byEmail.getStatusCode()).as("phone registration switch is live, body: %s", byEmail.getBody())
                    .isEqualTo(HttpStatus.BAD_REQUEST);
            String unverified = newEmail();
            seedUser("CLIENT", unverified, true, null, null);
            ResponseEntity<String> booking = postAs(accessToken(unverified), BOOKINGS_URL, Map.of());
            assertThat(json(booking).at("/data/code").asText())
                    .as("verified-phone switch is live, body: %s", booking.getBody())
                    .isEqualTo("PHONE_NOT_VERIFIED");
        }

        protected void registerSignInAndBook() throws Exception {
            assertOldRegistrationAndUnverifiedBookingRefused();
            String phone = newPhone();
            ResponseEntity<String> registered = post(REGISTER_URL, consent(clientBody(ticketWithAppCheck(phone))));
            assertThat(registered.getStatusCode()).as("register body: %s", registered.getBody())
                    .isEqualTo(HttpStatus.OK);
            String userId = json(registered).at("/data/auth/userId").asText();
            String access = accessToken("0" + phone.substring(4));

            var fixtures = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
            UUID masterId = fixtures.createIndependentMaster("prod-flags-" + UUID.randomUUID() + "@beautica.test");
            UUID masterServiceId = fixtures.createIndependentMasterService(masterId);
            fixtures.addWorkingHoursForEveryDay(masterId);
            ZonedDateTime startsAt = ZonedDateTime.now(TimeZones.KYIV).plusDays(2)
                    .withHour(12).withMinute(0).withSecond(0).withNano(0);

            ResponseEntity<String> booked = postAs(access, BOOKINGS_URL, Map.of(
                    "masterId", masterId.toString(),
                    "masterServiceId", masterServiceId.toString(),
                    "startsAt", startsAt.toOffsetDateTime().toString()));

            assertThat(booked.getStatusCode()).as("booking body: %s", booked.getBody()).isEqualTo(HttpStatus.CREATED);
            assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM bookings WHERE client_id = ?::uuid",
                    Integer.class, userId)).as("the new client's first booking").isEqualTo(1);
        }
    }
}
