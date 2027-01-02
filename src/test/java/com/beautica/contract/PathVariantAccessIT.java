package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.support.ClientIpHeaders;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.TestRestTemplate;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 703 — the same resource asked in a disguised spelling (trailing slash, an encoded letter, {@code ;x},
 * {@code //}) never gets past the internal key check, the per-IP rate limit or the login. Sent over a raw socket so
 * no client normalises or re-encodes the address: the request line holds the spelling byte for byte. The answer of
 * every spelling is also frozen.
 */
@ExtendWith(WireGolden.FailAfterRewrite.class)
@DisplayName("Phase 703 — disguised paths are refused, and stay refused across the upgrades")
class PathVariantAccessIT extends AbstractIntegrationTest {

    private static final String INTERNAL = "/api/v1/internal/catalog/categories";

    @Autowired
    private TestRestTemplate restTemplate;

    @Value("${app.internal-api-key}")
    private String internalApiKey;

    private record Answer(int status, String body) {
        @Override
        public String toString() {
            return status + (body.isEmpty() ? " empty" : " body");
        }
    }

    @Test
    @DisplayName("should refuse every spelling when the internal API is asked without the key")
    void should_refuseEverySpelling_when_internalApiAskedWithoutKey() throws IOException {
        assertThat(send("GET", INTERNAL, "198.51.100.10", "X-Internal-Key: " + internalApiKey).status())
                .as("control: the canonical path with the key").isEqualTo(200);
        assertThat(send("GET", INTERNAL, "198.51.100.10").status()).as("control: without the key").isEqualTo(401);
        List<String> spellings = List.of(INTERNAL + "/", "/api/v1/%69nternal/catalog/categories",
                "/api/v1/internal/catalog/categorie%73", INTERNAL + ";x", "/api/v1/internal;x/catalog/categories",
                "/api/v1//internal/catalog/categories", "//api/v1/internal/catalog/categories",
                // Traversal and double encoding: the key filter reads the normalised path, routing reads the raw one.
                "/api/v1/auth/%2e%2e/internal/catalog/categories",
                "/api/v1/auth%2F..%2Finternal/catalog/categories", "/api/v1/%2569nternal/catalog/categories",
                "/api/v1/auth\\..\\internal/catalog/categories", "/api/v1/auth/..%5Cinternal/catalog/categories");

        List<String> recorded = new ArrayList<>();
        for (String path : spellings) {
            Answer answer = send("GET", path, "198.51.100.11");
            assertThat(answer.status()).as("internal path %s without the key", path).isIn(400, 401, 404);
            recorded.add("GET " + path + " -> " + answer);
        }

        WireGolden.assertMatches("path-variants-internal", String.join("\n", recorded));
    }

    @Test
    @DisplayName("should keep limiting every spelling when a rate-limited path is exhausted")
    void should_keepLimiting_when_rateLimitedPathIsSpelledDifferently() throws IOException {
        List<String> recorded = new ArrayList<>();
        assertLimitHolds(recorded, "198.51.100.20", "/api/v1/book/otp/send",
                List.of("/api/v1/book/otp/send/", "/api/v1/book/%6Ftp/send", "/api/v1/book/otp/send;x",
                        "/api/v1/book//otp/send"));
        assertLimitHolds(recorded, "198.51.100.21", "/api/v1/book/otp/verify",
                List.of("/api/v1/book/otp/verify/", "/api/v1/book/%6Ftp/verify", "/api/v1/book/otp/verify;x",
                        "/api/v1/book//otp/verify"));

        WireGolden.assertMatches("path-variants-rate-limit", String.join("\n", recorded));
    }

    @Test
    @DisplayName("should ask for a login however a protected path is spelled")
    void should_askForLogin_when_protectedPathIsSpelledDifferently() throws IOException {
        List<String> spellings = List.of(
                "/api/v1/users/me/", "/api/v1/users/%6De", "/api/v1/users/me;x", "/api/v1//users/me",
                "/api/v1/bookings/me/", "/api/v1/bookings/%6De", "/api/v1/bookings/me;x", "/api/v1//bookings/me",
                "/api/v1/masters/me/", "/api/v1/masters/%6De", "/api/v1/masters/me;x", "/api/v1//masters/me");

        List<String> recorded = new ArrayList<>();
        for (String path : spellings) {
            Answer answer = send("GET", path, "198.51.100.30");
            assertThat(answer.status()).as("protected path %s without a login", path).isIn(400, 401, 404);
            recorded.add("GET " + path + " -> " + answer);
        }

        WireGolden.assertMatches("path-variants-protected", String.join("\n", recorded));
    }

    @Test
    @DisplayName("should open nothing more when the public health path is spelled differently")
    void should_openNothingMore_when_healthIsSpelledDifferently() throws IOException {
        List<String> spellings = List.of("/actuator/health", "/actuator/health/", "/actuator/%68ealth",
                "/actuator/health;x", "/actuator//health", "//actuator/health", "/actuator/health/%6Civeness",
                // Phase 795 D6 — the third public address; its component stays closed.
                "/actuator/health/daily/", "/actuator/health/dailyMail", "/actuator/health/daily/dailyMail");

        List<String> recorded = new ArrayList<>();
        for (String path : spellings) {
            Answer answer = send("GET", path, "198.51.100.40");
            assertThat(answer.status()).as("health path %s", path).isIn(200, 400, 401, 404);
            recorded.add("GET " + path + " -> " + answer);
        }

        // 795 D6: UptimeRobot must use a keyword monitor (GET); a HEAD is refused.
        Answer head = send("HEAD", "/actuator/health/daily", "198.51.100.40");
        assertThat(head.status()).as("HEAD /actuator/health/daily").isEqualTo(401);
        recorded.add("HEAD /actuator/health/daily -> " + head);

        WireGolden.assertMatches("path-variants-health", String.join("\n", recorded));
    }

    /** Exhausts the bucket on the real path, then no spelling may reach the handler from the same address. */
    private void assertLimitHolds(List<String> recorded, String ip, String path, List<String> spellings)
            throws IOException {
        Answer canonical = send("POST", path, ip);
        for (int i = 0; i < 30 && canonical.status() != 429; i++) {
            canonical = send("POST", path, ip);
        }
        assertThat(canonical.status()).as("%s is rate limited", path).isEqualTo(429);

        for (String spelling : spellings) {
            Answer answer = send("POST", spelling, ip);
            boolean handled = answer.status() != 429 && answer.status() != 401 && answer.status() != 404
                    && !(answer.status() == 400 && answer.body().isEmpty());
            assertThat(handled).as("%s reached the handler past the limit: %s", spelling, answer).isFalse();
            recorded.add("POST " + spelling + " -> " + answer);
        }
    }

    private Answer send(String method, String path, String clientIp, String... extraHeaders) throws IOException {
        URI root = URI.create(restTemplate.getRootUri());
        String body = "POST".equals(method) ? "{}" : "";
        StringBuilder request = new StringBuilder(method + " " + path + " HTTP/1.1\r\nHost: " + root.getHost()
                + "\r\nConnection: close\r\n" + ClientIpHeaders.CLIENT_IP + ": " + clientIp
                + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length() + "\r\n");
        for (String header : extraHeaders) {
            request.append(header).append("\r\n");
        }
        request.append("\r\n").append(body);
        try (Socket socket = new Socket(root.getHost(), root.getPort())) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
            String payload = response.substring(response.indexOf("\r\n\r\n") + 4);
            return new Answer(Integer.parseInt(response.substring(9, 12)), payload);
        }
    }
}
