package com.beautica.master;

import com.beautica.AbstractIntegrationTest;
import com.beautica.support.SpringDocWarmup;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B587 — the live in-memory OpenAPI document exposes {@code replaceExtraHours} as an optional boolean on both
 * override request schemas and does not leak the validation-only {@code isReplaceExtraHoursSingleDate()} getter.
 * Reads the live document only; never writes the spec snapshot.
 */
@TestPropertySource(properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.api-docs.path=/api-docs"
})
@DisplayName("B587 replaceExtraHours — /api-docs contract")
class ReplaceExtraHoursApiDocsContractIT extends AbstractIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OpenApiWebMvcResource openApiResource;

    private JsonNode schema(String name) throws Exception {
        SpringDocWarmup.warm(openApiResource);
        ResponseEntity<String> resp = restTemplate.getForEntity("/api-docs", String.class);
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        return objectMapper.readTree(resp.getBody()).path("components").path("schemas").path(name);
    }

    @ParameterizedTest(name = "{0} documents replaceExtraHours as an optional boolean")
    @ValueSource(strings = {"ScheduleOverrideRequest", "OverrideConflictQueryRequest"})
    @DisplayName("replaceExtraHours is an optional boolean on both request schemas")
    void should_exposeOptionalBoolean_when_requestSchemaIsPublished(String schemaName) throws Exception {
        JsonNode schema = schema(schemaName);

        assertThat(schema.isMissingNode()).as("schema %s must exist", schemaName).isFalse();
        assertThat(schema.path("properties").path("replaceExtraHours").path("type").asText())
                .as("replaceExtraHours type in %s", schemaName).isEqualTo("boolean");
        assertThat(schema.path("required").toString())
                .as("replaceExtraHours must stay optional in %s", schemaName)
                .doesNotContain("replaceExtraHours");
    }

    @Test
    @DisplayName("the validation-only getter replaceExtraHoursSingleDate is not exposed")
    void should_notExposeSingleDateValidator_when_querySchemaIsPublished() throws Exception {
        JsonNode properties = schema("OverrideConflictQueryRequest").path("properties");

        assertThat(properties.has("replaceExtraHoursSingleDate")).isFalse();
        assertThat(properties.has("replaceExtraHours")).isTrue();
    }
}
