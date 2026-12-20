package com.beautica.config;

import com.beautica.AbstractIntegrationTest;
import com.beautica.support.SpringDocWarmup;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Generator-clean OpenAPI naming: tag names are unique (no same-name/different-description duplicates) and no new
 * springdoc {@code _N} operationId suffix appears. Asserts the live {@code /api-docs}; never dumps the spec to a file.
 */
@TestPropertySource(properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.api-docs.path=/api-docs"
})
@DisplayName("/api-docs — tag and operationId naming contract")
class OpenApiNamingContractIT extends AbstractIntegrationTest {

    /** Pre-existing suffixed ids, frozen: the mobile client already depends on them. */
    private static final Set<String> FROZEN_SUFFIXED = Set.of(
            "availability_1", "book_1", "bookableDays_1", "getMastersBySalon_1", "send_1", "verify_1");

    private static final Pattern SUFFIXED = Pattern.compile(".*_\\d+$");

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OpenApiWebMvcResource openApiResource;

    private JsonNode spec() throws Exception {
        SpringDocWarmup.warm(openApiResource);
        ResponseEntity<String> response = restTemplate.getForEntity("/api-docs", String.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(response.getBody());
    }

    private static List<String> operationIds(JsonNode spec) {
        List<String> ids = new ArrayList<>();
        spec.path("paths").forEach(pathItem -> pathItem.forEach(op -> {
            if (op.has("operationId")) {
                ids.add(op.get("operationId").asText());
            }
        }));
        return ids;
    }

    @Test
    @DisplayName("tag names are unique")
    void should_haveUniqueTagNames_when_specIsGenerated() throws Exception {
        JsonNode spec = spec();

        List<String> names = new ArrayList<>();
        spec.path("tags").forEach(tag -> names.add(tag.path("name").asText()));

        assertThat(names).as("tag names").doesNotHaveDuplicates();
        assertThat(new HashSet<>(names)).isNotEmpty();
    }

    @Test
    @DisplayName("only the frozen operationIds carry a _N suffix")
    void should_haveOnlyFrozenSuffixedOperationIds_when_specIsGenerated() throws Exception {
        List<String> suffixed = operationIds(spec()).stream()
                .filter(id -> SUFFIXED.matcher(id).matches())
                .toList();

        assertThat(suffixed).isSubsetOf(FROZEN_SUFFIXED);
    }

    @Test
    @DisplayName("POST /auth/register is 'register'")
    void should_nameRegisterOperation_register() throws Exception {
        JsonNode op = spec().path("paths").path("/api/v1/auth/register").path("post");

        assertThat(op.path("operationId").asText()).isEqualTo("register");
    }

    @Test
    @DisplayName("POST /book/telegram/unlink is 'unlink'")
    void should_nameTelegramUnlinkOperation_unlink() throws Exception {
        JsonNode op = spec().path("paths").path("/api/v1/book/telegram/unlink").path("post");

        assertThat(op.path("operationId").asText()).isEqualTo("unlink");
    }
}
