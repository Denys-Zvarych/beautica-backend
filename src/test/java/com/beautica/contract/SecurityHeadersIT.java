package com.beautica.contract;

import com.beautica.support.ClientIpHeaders;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.io.IOException;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * Phase 703 — the full header set of one answer per status and producer is frozen before the Boot / Spring Security
 * upgrades. A header that appears, disappears or changes value fails here.
 */
@DisplayName("Phase 703 — response headers are frozen before the Boot upgrades")
class SecurityHeadersIT extends AbstractWireContractIT {

    private static final String MASTER_SLUG = "headers-master";
    private static final String SALON_SLUG = "headers-salon";

    @Test
    @DisplayName("should keep the headers when a signed-in read and the token answers succeed")
    void should_keepHeaders_when_requestSucceeds() throws Exception {
        seed().client(WireSeed.CLIENT_EMAIL);

        ResponseEntity<byte[]> login = call(HttpMethod.POST, "/api/v1/auth/login", json(),
                "{\"email\":\"" + WireSeed.CLIENT_EMAIL + "\",\"password\":\"Str0ngP@ss1!\"}");
        assertHeaders("headers-200-login", 200, login);
        JsonNode tokens = objectMapper.readTree(login.getBody()).path("data");

        assertHeaders("headers-200-refresh", 200, call(HttpMethod.POST, REFRESH_PATH, json(),
                "{\"refreshToken\":\"" + tokens.path("refreshToken").asText() + "\"}"));
        assertHeaders("headers-200-signed-in-read", 200,
                get("/api/v1/users/me", tokens.path("accessToken").asText()));
        // D6: forwarded headers are not trusted, so this must answer exactly like the request above.
        HttpHeaders forwarded = bearer(tokens.path("accessToken").asText());
        forwarded.set("X-Forwarded-Proto", "https");
        assertHeaders("headers-200-signed-in-read", 200,
                call(HttpMethod.GET, "/api/v1/users/me", forwarded, null));
    }

    @Test
    @DisplayName("should keep the headers when a request is refused or not found")
    void should_keepHeaders_when_requestIsRefused() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String token = seed.token(WireSeed.CLIENT_EMAIL);

        assertHeaders("headers-401-filter-chain", 401, get("/api/v1/users/me", null));
        assertHeaders("headers-404-unknown-path", 404, get("/api/v1/no-such-path", token));
        assertHeaders("headers-404-unknown-id", 404, get("/api/v1/masters/" + UUID.randomUUID(), null));

        MultiValueMap<String, Object> upload = new LinkedMultiValueMap<>();
        // One byte over max-file-size, and the whole request below Tomcat's max-swallow-size: a bigger body is cut off
        // mid-upload, and the client can then lose the 413 to a connection reset.
        upload.add("file", new ByteArrayResource(new byte[5 * 1024 * 1024 + 1]) {
            @Override
            public String getFilename() {
                return "big.jpg";
            }
        });
        HttpHeaders multipart = bearer(token);
        multipart.setContentType(MediaType.MULTIPART_FORM_DATA);
        assertHeaders("headers-413", 413, call(HttpMethod.POST, "/api/v1/media/avatar", multipart, upload));
    }

    @Test
    @DisplayName("should keep the headers when a role is forbidden or a limit is reached")
    void should_keepHeaders_when_requestIsForbiddenOrRateLimited() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);

        assertHeaders("headers-403-role", 403, get("/api/v1/salons/mine", seed.token(WireSeed.CLIENT_EMAIL)));

        // An address of its own: the context is shared, and the default 127.0.0.1 bucket must not be left exhausted.
        HttpHeaders otp = json();
        ClientIpHeaders.set(otp, "198.51.100.50");
        ResponseEntity<byte[]> limited = call(HttpMethod.POST, "/api/v1/book/otp/send", otp, "{}");
        for (int i = 0; i < 30 && limited.getStatusCode().value() != 429; i++) {
            limited = call(HttpMethod.POST, "/api/v1/book/otp/send", otp, "{}");
        }
        assertHeaders("headers-429", 429, limited);
    }

    @Test
    @DisplayName("should keep the headers when the public review invite is asked with HEAD")
    void should_keepHeaders_when_reviewInviteIsAskedWithHead() {
        assertHeaders("headers-head-review-invite", 404, call(HttpMethod.HEAD,
                "/api/v1/public/review-invites/no-such-token", new HttpHeaders(), null));
    }

    @Test
    @DisplayName("should keep the headers when the security chain fails with a 500")
    void should_keepHeaders_when_securityChainFails() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String token = seed.token(WireSeed.CLIENT_EMAIL);
        doThrow(new DataAccessResourceFailureException("wire-contract-internal-detail"))
                .when(tokensValidAfterCache).get(any());

        assertHeaders("headers-500-security-chain", 500, get("/api/v1/users/me", token));
    }

    @Test
    @DisplayName("should add no security header when the firewall refuses the path")
    void should_addNoSecurityHeader_when_firewallRefuses() {
        ResponseEntity<byte[]> response = get("/api/v1/users/me;x", null);

        assertHeaders("headers-400-firewall", 400, response);
        assertThat(response.getBody()).isNullOrEmpty();
    }

    @Test
    @DisplayName("should keep ETag and Cache-Control when the public booking pages are read")
    void should_keepEtagAndCacheControl_when_publicBookingPagesAreRead() {
        WireSeed seed = seed();
        WireSeed.Graph graph = seed.salonGraph();
        jdbcTemplate.update("UPDATE salons SET booking_slug = ? WHERE id = ?", SALON_SLUG, graph.salonId());
        UUID solo = seed.soloMaster();
        seed.soloService(solo);
        jdbcTemplate.update("UPDATE masters SET booking_slug = ? WHERE id = ?", MASTER_SLUG, solo);

        ResponseEntity<byte[]> master = get("/api/v1/book/" + MASTER_SLUG + "/info", null);
        assertHeaders("headers-200-book-master", 200, master);
        assertHeaders("headers-200-book-salon", 200, get("/api/v1/book/s/" + SALON_SLUG + "/info", null));

        HttpHeaders revalidate = new HttpHeaders();
        revalidate.setIfNoneMatch(master.getHeaders().getETag());
        assertHeaders("headers-304-book-master", 304,
                call(HttpMethod.GET, "/api/v1/book/" + MASTER_SLUG + "/info", revalidate, null));
        assertHeaders("headers-404-book-unknown-slug", 404, get("/api/v1/book/no-such-slug/info", null));
    }

    private static void assertHeaders(String golden, int status, ResponseEntity<byte[]> response) {
        assertThat(response.getStatusCode().value()).as("status of %s", golden).isEqualTo(status);
        WireGolden.assertMatches(golden, WireHeaders.of(response));
    }
}
