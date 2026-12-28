package com.beautica.contract;

import com.beautica.support.ClientIpHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.util.List;
import java.util.UUID;

/**
 * Phase 702 — one frozen answer per error status. Every status the phase lists is returned by some endpoint, so none
 * is skipped. {@code 409 duplicate data} and {@code 500} have no deterministic natural trigger (they are races and
 * bugs), so a temporary database trigger raises the failure under a real endpoint.
 *
 * <p>Validation cases break exactly ONE field: the order of several entries in {@code errors} follows Hibernate
 * Validator's violation set and is not stable.
 */
@DisplayName("Phase 702 — error bodies are frozen as wire text before the Boot upgrades")
class WireErrorBaselineIT extends AbstractWireContractIT {

    @Test
    @DisplayName("request error bodies are kept when the request is unreadable or invalid")
    void should_keepRequestErrorBodies_when_requestIsUnreadableOrInvalid() {
        assertWire("error-400-validation",
                call(HttpMethod.POST, "/api/v1/auth/forgot-password", json(), "{\"email\":\"not-an-email\"}"));
        assertWire("error-400-wrong-enum",
                call(HttpMethod.POST, "/api/v1/auth/register", json(), "{\"role\":\"NOPE\"}"));
        assertWire("error-400-broken-json", call(HttpMethod.POST, "/api/v1/auth/login", json(), "{\"identifier\":"));
        assertWire("error-405", call(HttpMethod.GET, "/api/v1/auth/login", new HttpHeaders(), null));

        HttpHeaders xml = new HttpHeaders();
        xml.setAccept(List.of(MediaType.APPLICATION_XML));
        assertWire("error-406", call(HttpMethod.GET, "/api/v1/service-categories", xml, null));

        HttpHeaders text = new HttpHeaders();
        text.setContentType(MediaType.TEXT_PLAIN);
        assertWire("error-415", call(HttpMethod.POST, "/api/v1/auth/login", text, "hello"));
    }

    @Test
    @DisplayName("error bodies stay JSON when the caller accepts only HTML")
    void should_keepJsonErrorBody_when_callerAcceptsOnlyHtml() {
        HttpHeaders htmlOnly = new HttpHeaders();
        htmlOnly.setAccept(List.of(MediaType.TEXT_HTML));
        assertWire("error-404-unknown-id",
                call(HttpMethod.GET, "/api/v1/masters/" + UUID.randomUUID(), htmlOnly, null));

        HttpHeaders htmlOnlyWithJsonBody = json();
        htmlOnlyWithJsonBody.setAccept(List.of(MediaType.TEXT_HTML));
        assertWire("error-400-broken-json",
                call(HttpMethod.POST, "/api/v1/auth/login", htmlOnlyWithJsonBody, "{\"identifier\":"));
    }

    @Test
    @DisplayName("security error bodies are kept when access is refused")
    void should_keepSecurityErrorBodies_when_accessIsRefused() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String client = seed.token(WireSeed.CLIENT_EMAIL);

        assertWire("error-401-filter-chain", get("/api/v1/users/me", null));
        assertWire("error-401-bad-token", get("/api/v1/users/me", "not-a-token"));

        HttpHeaders foreignOrigin = new HttpHeaders();
        foreignOrigin.setOrigin("https://evil.example");
        foreignOrigin.setAccessControlRequestMethod(HttpMethod.GET);
        assertWire("error-403-filter-chain",
                call(HttpMethod.OPTIONS, "/api/v1/users/me", foreignOrigin, null));

        assertWire("error-403-role", get("/api/v1/dashboard/revenue", client));
        assertWire("error-404-unknown-path", get("/api/v1/no-such-path", client));
        assertWire("error-404-unknown-id", get("/api/v1/masters/" + UUID.randomUUID(), null));
    }

    @Test
    @DisplayName("conflict bodies are kept when booking and data clash")
    void should_keepConflictBodies_when_bookingAndDataClash() throws Exception {
        WireSeed seed = seed();
        WireSeed.Graph graph = seed.salonGraph();
        String client = seed.token(WireSeed.CLIENT_EMAIL);
        seed.client("wire-rival@beautica.test");
        String rival = seed.token("wire-rival@beautica.test");

        assertWire("error-409-general", book(rival, graph, "2035-03-12T10:00:00+02:00"));
        assertWire("error-409-with-data-code", book(client, graph, "2035-03-12T10:00:00+02:00"));

        failOnUserUpdate("unique_violation");
        try {
            assertWire("error-409-duplicate-data", patchMe(client));
        } finally {
            dropUserUpdateFailure();
        }
    }

    @Test
    @DisplayName("the server error body is kept when an unhandled exception escapes")
    void should_keepServerErrorBody_when_anUnhandledExceptionEscapes() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String client = seed.token(WireSeed.CLIENT_EMAIL);

        failOnUserUpdate("raise_exception");
        try {
            assertWire("error-500", patchMe(client));
        } finally {
            dropUserUpdateFailure();
        }
    }

    @Test
    @DisplayName("gone, too large and unprocessable bodies are kept")
    void should_keepGoneTooLargeAndUnprocessableBodies_when_thoseStatusesAreReturned() throws Exception {
        WireSeed seed = seed();
        seed.retireMasterSlug("wire-retired-link");
        assertWire("error-410", get("/api/v1/book/wire-retired-link/info", null));

        WireSeed.Graph graph = seed.salonGraph();
        String client = seed.token(WireSeed.CLIENT_EMAIL);

        MultiValueMap<String, Object> upload = new LinkedMultiValueMap<>();
        upload.add("file", new ByteArrayResource(new byte[5 * 1024 * 1024 + 1]) {
            @Override
            public String getFilename() {
                return "big.jpg";
            }
        });
        HttpHeaders multipart = bearer(client);
        multipart.setContentType(MediaType.MULTIPART_FORM_DATA);
        assertWire("error-413", call(HttpMethod.POST, "/api/v1/media/avatar", multipart, upload));

        seed.futureBookingsOverDeletionCap(graph);
        assertWire("error-422", call(HttpMethod.DELETE, "/api/v1/users/me", bearer(client), null));
    }

    @Test
    @DisplayName("rate limit bodies are kept when both filters refuse")
    void should_keepRateLimitBodies_when_bothFiltersRefuse() throws Exception {
        // A client IP no other test uses, and a user created here: neither bucket is shared.
        HttpHeaders fromOneIp = json();
        ClientIpHeaders.set(fromOneIp, "203.0.113.72");
        for (int i = 0; i < 5; i++) {
            call(HttpMethod.POST, "/api/v1/service-types/suggest", fromOneIp, "{}");
        }
        assertWire("error-429-auth-filter",
                call(HttpMethod.POST, "/api/v1/service-types/suggest", fromOneIp, "{}"));

        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String client = seed.token(WireSeed.CLIENT_EMAIL);
        for (int i = 0; i < 10; i++) {
            call(HttpMethod.POST, "/api/v1/booking-links/master/regenerate", bearer(client), null);
        }
        assertWire("error-429-booking-filter",
                call(HttpMethod.POST, "/api/v1/booking-links/master/regenerate", bearer(client), null));
    }

    private org.springframework.http.ResponseEntity<byte[]> book(String token, WireSeed.Graph graph, String startsAt) {
        return call(HttpMethod.POST, "/api/v1/bookings", bearer(token), "{\"masterId\":\"" + graph.masterId()
                + "\",\"masterServiceId\":\"" + graph.serviceId() + "\",\"startsAt\":\"" + startsAt + "\"}");
    }

    private org.springframework.http.ResponseEntity<byte[]> patchMe(String token) {
        return call(HttpMethod.PATCH, "/api/v1/users/me", bearer(token), "{\"firstName\":\"Інна\"}");
    }

    private void failOnUserUpdate(String condition) {
        jdbcTemplate.execute("CREATE OR REPLACE FUNCTION wire_contract_fail() RETURNS trigger LANGUAGE plpgsql AS "
                + "$$ BEGIN RAISE EXCEPTION USING ERRCODE = '" + condition + "'; END $$");
        jdbcTemplate.execute("CREATE TRIGGER wire_contract_fail BEFORE UPDATE ON users "
                + "FOR EACH ROW EXECUTE FUNCTION wire_contract_fail()");
    }

    private void dropUserUpdateFailure() {
        jdbcTemplate.execute("DROP TRIGGER IF EXISTS wire_contract_fail ON users");
        jdbcTemplate.execute("DROP FUNCTION IF EXISTS wire_contract_fail()");
    }
}
