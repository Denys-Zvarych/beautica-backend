package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.BookingTestFixtures;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 703 — in the full app the page size is capped at 100 and the JSON reader limits refuse with 400. */
@DisplayName("Phase 703 — page and JSON limits hold in the full app")
class AppLimitsIT extends AbstractIntegrationTest {

    private static final String LOGIN = "/api/v1/auth/login";
    private static final int MAX_STRING = 65_536;
    private static final int MAX_DEPTH = 64;
    private static final int MAX_NUMBER = 100;

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private RequestMappingHandlerAdapter requestMappingHandlerAdapter;

    /** The reader limits below sit on the Jackson 2 mapper only; Boot 4 picks Jackson 3 unless it is told not to. */
    @Test
    @DisplayName("should read and write the API JSON with Jackson 2")
    void should_useJackson2Converter_when_apiHandlesJson() {
        assertThat(requestMappingHandlerAdapter.getMessageConverters())
                .hasAtLeastOneElementOfType(MappingJackson2HttpMessageConverter.class)
                // By exact class: Spring Data's projection converter extends it and reads @ProjectedPayload only.
                .noneMatch(converter -> converter.getClass() == JacksonJsonHttpMessageConverter.class);
    }

    @Test
    @DisplayName("should cap the page size at 100 when a larger one is asked")
    void should_capPageSize_when_largerIsAsked() throws Exception {
        BookingTestFixtures fixtures = new BookingTestFixtures(restTemplate, jdbcTemplate, objectMapper, passwordEncoder);
        fixtures.createUser("limits-client@beautica.test", "CLIENT", null);
        HttpHeaders headers = fixtures.bearerHeaders(fixtures.tokenFor("limits-client@beautica.test"));

        ResponseEntity<String> response = restTemplate.exchange("/api/v1/bookings/me?size=10000", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(objectMapper.readTree(response.getBody()).path("data").path("size").asInt())
                .as("body %s", response.getBody()).isEqualTo(100);
    }

    /** Past the limit the answer must be the unreadable-body one, so validation cannot stand in for the reader. */
    @ParameterizedTest(name = "{0}")
    @CsvSource({"string", "nesting", "number"})
    @DisplayName("should refuse with 400 only when a JSON reader limit is passed")
    void should_refuseWith400_when_jsonLimitIsPassed(String limit) {
        ResponseEntity<String> atLimit = login(body(limit, false));
        ResponseEntity<String> over = login(body(limit, true));
        ResponseEntity<String> broken = login("{\"identifier\":");

        String unreadable = masked(broken);
        assertThat(masked(atLimit)).as("%s at the limit is read: validation or wrong credentials", limit)
                .isNotEqualTo(unreadable);
        assertThat(over.getStatusCode().value()).as("%s over the limit: %s", limit, over.getBody()).isEqualTo(400);
        assertThat(masked(over)).as("%s is refused while reading, like broken JSON", limit).isEqualTo(unreadable);
    }

    /** Spring 7 would register a YAML converter on its own, and it has none of the reader limits above. */
    @Test
    @DisplayName("should refuse with 415 when the request body is YAML")
    void should_refuseWith415_when_bodyIsYaml() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_YAML);

        ResponseEntity<String> response = restTemplate.exchange(LOGIN, HttpMethod.POST,
                new HttpEntity<>("email: nobody@beautica.test\npassword: wrong-password-1\n", headers), String.class);

        assertThat(response.getStatusCode().value()).as("body %s", response.getBody()).isEqualTo(415);
    }

    @Test
    @DisplayName("should refuse with 406 when a YAML answer is asked for")
    void should_refuseWith406_when_yamlIsAccepted() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_YAML));

        ResponseEntity<String> response = restTemplate.exchange("/api/v1/service-categories", HttpMethod.GET,
                new HttpEntity<>(headers), String.class);

        assertThat(response.getStatusCode().value()).as("body %s", response.getBody()).isEqualTo(406);
    }

    private static String masked(ResponseEntity<String> response) {
        return response.getStatusCode().value() + " " + WireMasker.mask(response.getBody(), Map.of());
    }

    private static String body(String limit, boolean over) {
        int extra = over ? 1 : 0;
        String value = switch (limit) {
            case "string" -> "\"" + "a".repeat(MAX_STRING + extra) + "\"";
            // The root object is one level itself.
            case "nesting" -> "[".repeat(MAX_DEPTH - 1 + extra) + "]".repeat(MAX_DEPTH - 1 + extra);
            case "number" -> "1".repeat(MAX_NUMBER + extra);
            default -> throw new IllegalArgumentException(limit);
        };
        // A string and a number are read into the bound password; nesting goes into a skipped field.
        String field = "nesting".equals(limit) ? "probe" : "password";
        String password = "password".equals(field) ? "" : ",\"password\":\"wrong-password-1\"";
        return "{\"email\":\"nobody@beautica.test\",\"" + field + "\":" + value + password + "}";
    }

    private ResponseEntity<String> login(String body) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return restTemplate.exchange(LOGIN, HttpMethod.POST, new HttpEntity<>(body, headers), String.class);
    }
}
