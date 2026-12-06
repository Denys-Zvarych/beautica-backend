package com.beautica.booking;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The wish-list reads ({@code GET}/{@code HEAD /api/v1/favorites/**}) share ONE per-user 30/min bucket in
 * {@code BookingRateLimitFilter}, here driven through the real Security chain + real JWT principal. The test profile
 * lifts the capacity to 100000 so unrelated suites never trip it; this class pins it back to the production default (30)
 * and proves the 31st call is a 429 with {@code Retry-After}, that HEAD draws from the SAME bucket (Spring routes HEAD to
 * the GET handler — a GET-only matcher would let HEAD bypass the cap), and that the bucket is per user, not global.
 */
@TestPropertySource(properties = "app.rate-limit.favorites-read-capacity=30")
@DisplayName("GET/HEAD /favorites/** — per-user 30/min bucket under real Security (Testcontainers)")
class FavoritesReadRateLimitIT extends AbstractStaffBookingIT {

    private static final int CAPACITY = 30;
    private static final String MASTERS = "/api/v1/favorites/masters";
    private static final String SERVICES = "/api/v1/favorites/services";

    @Test
    @DisplayName("30 GETs across two favourites routes → 200, the 31st GET → 429 with Retry-After, and a HEAD right after → 429")
    void should_return429OnCall31AndOnHead_when_clientExhaustsFavoritesBucket() {
        String token = tokenFor(insertUser("CLIENT", null).email());

        for (int i = 0; i < CAPACITY; i++) {
            ResponseEntity<String> ok = call(HttpMethod.GET, i % 2 == 0 ? MASTERS : SERVICES, token);
            assertThat(ok.getStatusCode()).as("call %d must still be inside the 30/min budget", i + 1).isEqualTo(HttpStatus.OK);
        }
        ResponseEntity<String> thirtyFirst = call(HttpMethod.GET, MASTERS, token);
        ResponseEntity<String> head = call(HttpMethod.HEAD, MASTERS, token);

        assertThat(thirtyFirst.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(thirtyFirst.getHeaders().getFirst("Retry-After")).isEqualTo("60");
        assertThat(head.getStatusCode()).as("HEAD shares the GET bucket").isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("15 GETs + 15 HEADs spend the same 30 tokens: the 31st call is 429 — HEAD cannot bypass the cap")
    void should_countHeadAgainstTheSameBucket_when_headAndGetAreMixed() {
        String token = tokenFor(insertUser("CLIENT", null).email());

        for (int i = 0; i < CAPACITY; i++) {
            HttpMethod method = i % 2 == 0 ? HttpMethod.GET : HttpMethod.HEAD;
            assertThat(call(method, MASTERS, token).getStatusCode()).as("%s call %d", method, i + 1).isEqualTo(HttpStatus.OK);
        }

        assertThat(call(HttpMethod.GET, MASTERS, token).getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
    }

    @Test
    @DisplayName("the bucket is per user: after client A is throttled, client B's first read is still 200")
    void should_keepAnotherClientUnthrottled_when_firstClientIsExhausted() {
        String tokenA = tokenFor(insertUser("CLIENT", null).email());
        String tokenB = tokenFor(insertUser("CLIENT", null).email());
        for (int i = 0; i < CAPACITY; i++) {
            call(HttpMethod.GET, MASTERS, tokenA);
        }

        ResponseEntity<String> a = call(HttpMethod.GET, MASTERS, tokenA);
        ResponseEntity<String> b = call(HttpMethod.GET, MASTERS, tokenB);

        assertThat(a.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(b.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> call(HttpMethod method, String url, String token) {
        return restTemplate.exchange(url, method, new HttpEntity<>(bearerHeaders(token)), String.class);
    }
}
