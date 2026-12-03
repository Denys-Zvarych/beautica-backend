package com.beautica.master;

import com.beautica.AbstractIntegrationTest;
import com.beautica.support.SpringDocWarmup;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B582 regression — an explicit 400 {@code @ApiResponse} must not make springdoc drop the inferred success
 * response: the mobile client is generated from this document. Reads the live document only.
 */
@TestPropertySource(properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.api-docs.path=/api-docs"
})
@DisplayName("weekly-schedules write endpoints — /api-docs contract")
class WeeklyScheduleApiDocsContractIT extends AbstractIntegrationTest {

    private static final String SUCCESS_REF = "#/components/schemas/ApiResponseWeeklyScheduleResponse";
    private static final String ERROR_REF = "#/components/schemas/ScheduleErrorEnvelope";

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OpenApiWebMvcResource openApiResource;

    @ParameterizedTest(name = "{0} {1}: {2} -> envelope, 400 -> ScheduleErrorEnvelope")
    @CsvSource({
            "post, /api/v1/masters/{masterId}/weekly-schedules, 201",
            "put, /api/v1/masters/{masterId}/weekly-schedules/{scheduleId}, 200"
    })
    @DisplayName("keeps the success schema next to the 400 envelope")
    void should_documentSuccessAndError_when_weeklyScheduleWriteIsPublished(
            String method, String path, String successCode) throws Exception {
        SpringDocWarmup.warm(openApiResource);
        ResponseEntity<String> resp = restTemplate.getForEntity("/api-docs", String.class);
        assertThat(resp.getStatusCode()).as(resp.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode responses = objectMapper.readTree(resp.getBody())
                .path("paths").path(path).path(method).path("responses");

        assertThat(responses.path(successCode).path("content").path("*/*").path("schema").path("$ref").asText())
                .as("%s %s success schema", method, path).isEqualTo(SUCCESS_REF);
        assertThat(responses.path("400").path("content").path("*/*").path("schema").path("$ref").asText())
                .as("%s %s 400 schema", method, path).isEqualTo(ERROR_REF);
    }
}
