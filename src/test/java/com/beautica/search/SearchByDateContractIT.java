package com.beautica.search;

import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.common.TimeZones;
import com.beautica.support.BookableMasterSeeder;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 757 — the HTTP contract of {@code dateFrom} / {@code dateTo}, on both search endpoints. */
@Import(SearchByDateContractIT.ClockBean.class)
@DisplayName("Search by day or period — HTTP contract")
class SearchByDateContractIT extends AbstractIntegrationTest {

    /** 2027-03-01 10:00 Kyiv. */
    private static final Instant NOW = ZonedDateTime.of(2027, 3, 1, 10, 0, 0, 0, TimeZones.KYIV).toInstant();
    private static final String MASTERS = "/api/v1/search/masters";
    private static final String SALONS = "/api/v1/search/salons";
    private static final String TODAY = "2027-03-01";

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockBean {
        /** Named {@code systemClock} so it replaces the production bean. */
        @Bean
        MutableTestClock systemClock() {
            return new MutableTestClock(NOW);
        }
    }

    @Autowired
    private JwtTokenProvider jwtTokenProvider;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private org.springframework.boot.resttestclient.TestRestTemplate http;

    private UUID userId;
    private String token;

    static Stream<String> endpoints() {
        return Stream.of(MASTERS, SALONS);
    }

    @BeforeEach
    void signIn() {
        UUID masterId = BookableMasterSeeder.insertIndependentMaster(jdbcTemplate, "Contract");
        userId = jdbcTemplate.queryForObject("SELECT user_id FROM masters WHERE id = ?", UUID.class, masterId);
        token = tokenIssuedAt(NOW);
    }

    private String tokenIssuedAt(Instant issuedAt) {
        String email = jdbcTemplate.queryForObject("SELECT email FROM users WHERE id = ?", String.class, userId);
        return jwtTokenProvider.generateAccessToken(userId, email, Role.INDEPENDENT_MASTER, issuedAt);
    }

    private ResponseEntity<String> get(String url, String bearer) {
        return get(url, bearer, new HttpHeaders());
    }

    private ResponseEntity<String> get(String url, String bearer, HttpHeaders headers) {
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        return http.exchange(URI.create(url), HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String dates(String base, String from, String to) {
        return base + "?dateFrom=" + enc(from) + "&dateTo=" + enc(to);
    }

    private JsonNode body(ResponseEntity<String> response) {
        return objectMapper.readTree(response.getBody());
    }

    private void assertFieldError(ResponseEntity<String> response, String field) {
        assertThat(response.getStatusCode().value()).isEqualTo(400);
        assertThat(body(response).path("errors").propertyNames()).containsExactly(field);
    }

    static Stream<org.junit.jupiter.params.provider.Arguments> badFormats() {
        List<String> values = List.of("", "1/2/27", "01/02/2027", "2027-03-02Z", "2027-03-02+02:00",
                "2027-03-02T10:00", "+999999999-01-01", "2027-02-30");
        return endpoints().flatMap(url -> values.stream()
                .map(value -> org.junit.jupiter.params.provider.Arguments.of(url, value)));
    }

    @ParameterizedTest
    @MethodSource("badFormats")
    void should_answer400WithoutRepeatingTheValue_when_formatIsWrong(String url, String value) {
        ResponseEntity<String> from = get(dates(url, value, TODAY), token);
        ResponseEntity<String> to = get(dates(url, TODAY, value), token);

        assertFieldError(from, "dateFrom");
        assertFieldError(to, "dateTo");
        if (!value.isEmpty()) {
            assertThat(from.getBody()).doesNotContain(value);
            assertThat(to.getBody()).doesNotContain(value);
        }
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void should_answer400_when_parameterIsSentTwice(String url) {
        assertFieldError(get(dates(url, TODAY, TODAY) + "&dateFrom=" + TODAY, token), "dateFrom");
        assertFieldError(get(dates(url, TODAY, TODAY) + "&dateTo=" + TODAY, token), "dateTo");
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void should_nameTheMissingField_when_onlyOneIsSent(String url) {
        assertFieldError(get(url + "?dateFrom=" + TODAY, token), "dateTo");
        assertFieldError(get(url + "?dateTo=" + TODAY, token), "dateFrom");
    }

    @ParameterizedTest
    @CsvSource({
            "2027-03-05, 2027-03-04",
            "2027-03-01, 2027-04-01",
            "2029-03-01, 2029-03-01",
            "2027-02-28, 2027-02-28",
    })
    void should_answer400OnDateTo_when_rangeRuleFails(String from, String to) {
        assertFieldError(get(dates(MASTERS, from, to), token), "dateTo");
        assertFieldError(get(dates(SALONS, from, to), token), "dateTo");
    }

    @ParameterizedTest
    @CsvSource({"2027-03-01, 2027-03-31", "2027-02-20, 2027-03-01", "2029-02-28, 2029-02-28"})
    void should_answer200_when_periodIsValid(String from, String to) {
        assertThat(get(dates(MASTERS, from, to), token).getStatusCode().value()).isEqualTo(200);
        assertThat(get(dates(SALONS, from, to), token).getStatusCode().value()).isEqualTo(200);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void should_answer401_when_validDatesWithoutLiveSession(String url) {
        assertThat(get(dates(url, TODAY, TODAY), null).getStatusCode().value()).isEqualTo(401);
        assertThat(get(dates(url, TODAY, TODAY), tokenIssuedAt(NOW.minus(Duration.ofDays(2))))
                .getStatusCode().value()).isEqualTo(401);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void should_answer200_when_noDatesAndNoSession(String url) {
        assertThat(get(url, null).getStatusCode().value()).isEqualTo(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"%21dateFrom=2027-03-01&%21dateTo=2027-03-01", "_dateFrom=2027-03-01&_dateTo=x",
            "%21page=5", "_page=5"})
    void should_ignorePrefixedParameters_when_sent(String query) {
        for (String url : List.of(MASTERS, SALONS)) {
            ResponseEntity<String> response = get(url + "?" + query, null);

            assertThat(response.getStatusCode().value()).isEqualTo(200);
            assertThat(body(response).path("data").path("page").asInt()).isZero();
        }
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void should_servePageZero_when_pageIsSentAsHeader(String url) {
        HttpHeaders headers = new HttpHeaders();
        headers.add("page", "5");

        ResponseEntity<String> response = get(url, null, headers);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(body(response).path("data").path("page").asInt()).isZero();
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void should_searchWithoutDates_when_datesAreSentAsHeaders(String url) {
        HttpHeaders headers = new HttpHeaders();
        headers.add("dateFrom", TODAY);
        headers.add("dateTo", TODAY);

        ResponseEntity<String> response = get(url, null, headers);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void should_checkDatesAndSessionBeforeShortQuery_when_queryHasTwoLetters(String url) {
        String past = dates(url, "2027-02-01", "2027-02-01") + "&q=ab";
        String valid = dates(url, TODAY, TODAY) + "&q=ab";

        assertFieldError(get(past, token), "dateTo");
        assertThat(get(valid, null).getStatusCode().value()).isEqualTo(401);
        assertThat(get(valid, token).getStatusCode().value()).isEqualTo(200);
    }

    @ParameterizedTest
    @MethodSource("endpoints")
    void should_answer429WithRetryAfter_when_accountIsOverItsLimit(String url) {
        String shortQuery = dates(url, TODAY, TODAY) + "&q=ab";
        for (int i = 0; i < 60; i++) {
            assertThat(get(shortQuery, token).getStatusCode().value()).isEqualTo(200);
        }

        ResponseEntity<String> refused = get(shortQuery, token);

        assertThat(refused.getStatusCode().value()).isEqualTo(429);
        assertThat(refused.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isNotBlank();
    }
}
