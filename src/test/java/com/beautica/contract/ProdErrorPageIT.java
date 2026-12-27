package com.beautica.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 702 — a real server with the error settings of {@code application-prod.yml} discloses nothing.
 *
 * <p>Recorded as is: {@code /error} is not {@code permitAll}, so the ERROR dispatch of an anonymous request is itself
 * refused and both cases answer an empty 401. Only an authenticated {@code GET /error} renders Boot's error body.
 */
@DisplayName("Phase 702 — the production error page shows no message, stack trace or binding errors")
class ProdErrorPageIT extends AbstractWireContractIT {

    private static final Map<String, Pattern> BOOT_ERROR_BODY = Map.of("timestamp", WireMasker.ERROR_TIMESTAMP);
    private static final String ASK_FOR_DETAIL = "?message=true&trace=true&errors=true";

    @Test
    @DisplayName("should disclose nothing when the path is unknown")
    void should_discloseNothing_when_pathIsUnknown() {
        ResponseEntity<byte[]> response = get("/no-such-path", null);

        assertDisclosesNothing(response);
        assertWire("prod-error-unknown-path", response, BOOT_ERROR_BODY);
    }

    @Test
    @DisplayName("should disclose nothing when a filter fails")
    void should_discloseNothing_when_aFilterFails() {
        int callsBefore = FAILING_FILTER_CALLS.get();

        ResponseEntity<byte[]> response = get(FAILING_PATH + ASK_FOR_DETAIL, null);

        assertThat(FAILING_FILTER_CALLS.get()).as("the failing filter ran").isGreaterThan(callsBefore);
        assertDisclosesNothing(response);
        assertWire("prod-error-failing-filter", response, BOOT_ERROR_BODY);
    }

    @Test
    @DisplayName("should disclose nothing when /error is asked for detail")
    void should_discloseNothing_when_errorEndpointIsAskedForDetail() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);

        ResponseEntity<byte[]> response = get("/error" + ASK_FOR_DETAIL, seed.token(WireSeed.CLIENT_EMAIL));

        assertDisclosesNothing(response);
        assertWire("prod-error-endpoint", response, BOOT_ERROR_BODY);
    }

    @Test
    @DisplayName("should hide message, stack trace and binding errors when the failure carries all three")
    void should_hideEveryDetail_when_failureCarriesBindingErrors() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        HttpHeaders headers = bearer(seed.token(WireSeed.CLIENT_EMAIL));
        headers.set(ERROR_DETAIL_HEADER, "1");

        ResponseEntity<byte[]> response = call(HttpMethod.GET, "/error" + ASK_FOR_DETAIL, headers, null);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertDisclosesNothing(response);
        assertThat(new String(response.getBody(), StandardCharsets.UTF_8)).doesNotContain(
                BINDING_SENTINEL, MESSAGE_SENTINEL, "wireTarget", "wireField", "BindException",
                "org.springframework", "\tat ", "\\tat ", "at org.", "at java.");
        assertWire("prod-error-binding-failure", response, BOOT_ERROR_BODY);
    }

    private static void assertDisclosesNothing(ResponseEntity<byte[]> response) {
        String body = response.getBody() == null ? "" : new String(response.getBody(), StandardCharsets.UTF_8);
        assertThat(response.getStatusCode().isError()).as("status %s", response.getStatusCode()).isTrue();
        assertThat(body).doesNotContain("\"message\"", "\"trace\"", "\"errors\"", "\"exception\"",
                "wire-contract-internal-detail", "IllegalStateException", "com.beautica");
    }
}
