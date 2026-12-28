package com.beautica.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 703 — the CORS answers (status and every header) are frozen before the Boot / Spring Security upgrades. */
@DisplayName("Phase 703 — CORS answers are frozen before the Boot upgrades")
class CorsBaselineIT extends AbstractWireContractIT {

    private static final String ALLOWED = "http://localhost:3000";
    private static final String PUBLIC_BASE = "https://api.beautica.test";
    private static final String FOREIGN = "https://evil.example";
    private static final String CONFIRM = "/api/v1/moderation/actions/confirm";
    private static final String PROTECTED = "/api/v1/users/me";

    @Test
    @DisplayName("should admit only the website origin when the path has the default policy")
    void should_admitOnlyWebsiteOrigin_when_defaultPolicy() {
        assertCors("cors-preflight-allowed", 200, preflight(PROTECTED, ALLOWED, HttpMethod.PATCH, "authorization"));
        assertCors("cors-preflight-foreign", 403, preflight(PROTECTED, FOREIGN, HttpMethod.GET, null));
        assertCors("cors-preflight-header-not-allowed", 403,
                preflight(PROTECTED, ALLOWED, HttpMethod.GET, "x-internal-key"));

        HttpHeaders simple = new HttpHeaders();
        simple.setOrigin(ALLOWED);
        assertCors("cors-simple-allowed", 200,
                call(HttpMethod.GET, "/api/v1/service-categories", simple, null));
    }

    @Test
    @DisplayName("should admit only the API origin when the moderation confirm page posts")
    void should_admitOnlyApiOrigin_when_moderationConfirm() {
        assertCors("cors-preflight-confirm-api-origin", 200, preflight(CONFIRM, PUBLIC_BASE, HttpMethod.POST, null));
        assertCors("cors-preflight-confirm-website-origin", 403, preflight(CONFIRM, ALLOWED, HttpMethod.POST, null));
        assertCors("cors-preflight-confirm-foreign", 403, preflight(CONFIRM, FOREIGN, HttpMethod.POST, null));
    }

    @Test
    @DisplayName("should refuse a plain request when it comes from a foreign origin")
    void should_refusePlainRequest_when_originIsForeign() {
        HttpHeaders foreign = new HttpHeaders();
        foreign.setOrigin(FOREIGN);

        assertCors("cors-simple-foreign", 403, call(HttpMethod.GET, "/api/v1/service-categories", foreign, null));
    }

    private ResponseEntity<byte[]> preflight(String path, String origin, HttpMethod method, String requestHeader) {
        HttpHeaders headers = new HttpHeaders();
        headers.setOrigin(origin);
        headers.setAccessControlRequestMethod(method);
        if (requestHeader != null) {
            headers.add(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, requestHeader);
        }
        return call(HttpMethod.OPTIONS, path, headers, null);
    }

    private static void assertCors(String golden, int status, ResponseEntity<byte[]> response) {
        assertThat(response.getStatusCode().value()).as("status of %s", golden).isEqualTo(status);
        WireGolden.assertMatches(golden, WireHeaders.of(response));
    }
}
