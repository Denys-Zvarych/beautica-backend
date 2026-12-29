package com.beautica.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;

/**
 * Phase 702 — a real server with the error settings of {@code application-prod.yml} discloses nothing.
 *
 * <p>Phase 750: the ERROR dispatch is {@code permitAll}, so a failure in a filter answers 500 with Boot's error body.
 * A direct {@code GET /error} and an unknown path still need a login.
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
    @DisplayName("should answer 500 when the token validity lookup fails inside the JWT filter")
    void should_answer500_when_tokenValidityLookupFails() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String token = seed.token(WireSeed.CLIENT_EMAIL);
        doThrow(new DataAccessResourceFailureException("wire-contract-internal-detail"))
                .when(tokensValidAfterCache).get(any());

        ResponseEntity<byte[]> response = get("/api/v1/users/me", token);

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertDisclosesNothing(response);
        assertSecurityHeaders(response);
    }

    @Test
    @DisplayName("should keep the security headers when a request without a token is refused")
    void should_keepSecurityHeaders_when_requestHasNoToken() {
        ResponseEntity<byte[]> response = get("/api/v1/users/me", null);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertSecurityHeaders(response);
    }

    @Test
    @DisplayName("should answer 500 when a filter fails on the public token refresh")
    void should_answer500_when_aFilterFailsOnRefresh() {
        HttpHeaders headers = json();
        headers.set(FAIL_REFRESH_HEADER, "1");

        ResponseEntity<byte[]> response = call(HttpMethod.POST, REFRESH_PATH, headers, "{}");

        assertThat(response.getStatusCode().value()).isEqualTo(500);
        assertDisclosesNothing(response);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/v1/users/me;x", "/api/v1//users/me"})
    @DisplayName("should answer an empty 400 when the firewall refuses the path")
    void should_answerEmpty400_when_firewallRefusesThePath(String path) {
        ResponseEntity<byte[]> response = get(path, null);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(response.getBody()).isNullOrEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "GET /api/v1/service-categories | Accept        | ''",
            "GET /api/v1/users/me           | Authorization | ''"})
    @DisplayName("should answer an empty 400 when the firewall refuses a header value that is read")
    void should_answerEmpty400_when_readHeaderValueIsRefused(String requestLine, String header, String body)
            throws IOException {
        String response = rawExchange(requestLine, header + ": \u0080", body);

        assertEmpty400(response);
    }

    /** The key is read after the body, so the body has to pass validation for the firewall to be reached. */
    @Test
    @DisplayName("should answer an empty 400 when the firewall refuses the Idempotency-Key of a booking")
    void should_answerEmpty400_when_idempotencyKeyIsRefused() throws Exception {
        WireSeed seed = seed();
        seed.client(WireSeed.CLIENT_EMAIL);
        String startsAt = ZonedDateTime.now(ZoneOffset.UTC).plusDays(7).format(DateTimeFormatter.ISO_INSTANT);
        String body = "{\"masterId\":\"" + UUID.randomUUID() + "\",\"masterServiceId\":\"" + UUID.randomUUID()
                + "\",\"startsAt\":\"" + startsAt + "\"}";

        String response = rawExchange("POST /api/v1/bookings",
                "Authorization: Bearer " + seed.token(WireSeed.CLIENT_EMAIL) + "\r\nIdempotency-Key: \u0080", body);

        assertEmpty400(response);
    }

    /** Phase 709 D12: Spring 7.1 no longer copies every header to read a body, so an unread one is not checked. */
    @Test
    @DisplayName("should answer as without it when a header nobody reads holds a refused byte")
    void should_answerAsWithoutIt_when_unreadHeaderValueIsRefused() throws IOException {
        // One validation error only: the order of two in the body is not fixed.
        String login = "{\"email\":\"nobody@beautica.test\"}";
        String without = rawExchange("POST /api/v1/auth/login", "X-Other: 1", login);

        String refused = rawExchange("POST /api/v1/auth/login", "X-Wire-Probe: \u0080", login);

        assertThat(statusLine(refused)).isEqualTo(statusLine(without));
        assertThat(withoutRequestId(bodyOf(refused))).isEqualTo(withoutRequestId(bodyOf(without)));
    }

    @Test
    @DisplayName("should answer an empty 406 when Accept lists too many types to negotiate")
    void should_answerEmpty406_when_acceptListsTooManyTypes() {
        HttpHeaders headers = new HttpHeaders();
        // Phase 705 D6: the 26 entries must differ. Spring 6.2.19 collapses identical copies before the 50-entry limit.
        headers.set(HttpHeaders.ACCEPT, IntStream.rangeClosed(1, 26)
                .mapToObj(i -> String.format(Locale.ROOT, "*/*;q=0.%02d", i))
                .collect(Collectors.joining(",")));

        ResponseEntity<byte[]> response = call(HttpMethod.GET, "/api/v1/service-categories", headers, null);

        assertThat(response.getStatusCode().value()).isEqualTo(406);
        assertThat(response.getBody()).isNullOrEmpty();
    }

    @Test
    @DisplayName("should answer an empty 401 when /error is asked for without a login")
    void should_answerEmpty401_when_errorEndpointIsAskedWithoutLogin() {
        ResponseEntity<byte[]> response = get("/error", null);

        assertThat(response.getStatusCode().value()).isEqualTo(401);
        assertThat(response.getBody()).isNullOrEmpty();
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

    /**
     * A raw socket, because HTTP clients refuse or re-encode a non-ASCII header byte. ISO-8859-1 writes
     * {@code U+0080} as the single byte {@code 0x80}.
     */
    private String rawExchange(String requestLine, String header, String body) throws IOException {
        URI root = URI.create(restTemplate.getRootUri());
        String request = requestLine + " HTTP/1.1\r\nHost: " + root.getHost() + "\r\nConnection: close\r\n"
                + "Content-Type: application/json\r\nContent-Length: " + body.length() + "\r\n"
                + header + "\r\n\r\n" + body;
        try (Socket socket = new Socket(root.getHost(), root.getPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private static void assertEmpty400(String response) {
        assertThat(response).startsWith("HTTP/1.1 400");
        assertThat(bodyOf(response)).isEmpty();
    }

    private static String statusLine(String response) {
        return response.substring(0, response.indexOf("\r\n"));
    }

    private static String bodyOf(String response) {
        return response.substring(response.indexOf("\r\n\r\n") + 4);
    }

    private static String withoutRequestId(String body) {
        return body.replaceAll("\"requestId\":\"[^\"]*\"", "\"requestId\":\"*\"");
    }

    private static void assertSecurityHeaders(ResponseEntity<byte[]> response) {
        assertThat(response.getHeaders().getFirst("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getHeaders().getCacheControl()).contains("no-store");
    }

    private static void assertDisclosesNothing(ResponseEntity<byte[]> response) {
        String body = response.getBody() == null ? "" : new String(response.getBody(), StandardCharsets.UTF_8);
        assertThat(response.getStatusCode().isError()).as("status %s", response.getStatusCode()).isTrue();
        assertThat(body).doesNotContain("\"message\"", "\"trace\"", "\"errors\"", "\"exception\"",
                "wire-contract-internal-detail", "IllegalStateException", "DataAccessResourceFailureException",
                "com.beautica");
    }
}
