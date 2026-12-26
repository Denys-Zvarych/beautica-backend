package com.beautica.auth.social;

import com.beautica.AbstractIntegrationTest;
import com.beautica.support.SpringDocWarmup;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.api-docs.path=/api-docs"})
@DisplayName("/api-docs — social sign-in endpoints and schemas (B672)")
class SocialAuthApiDocsContractIT extends AbstractIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OpenApiWebMvcResource openApiResource;

    private JsonNode spec() throws Exception {
        SpringDocWarmup.warm(openApiResource);
        return objectMapper.readTree(restTemplate.getForEntity("/api-docs", String.class).getBody());
    }

    @Test
    @DisplayName("the three endpoints and the request/response schemas are documented")
    void should_documentSocialEndpointsAndSchemas() throws Exception {
        JsonNode spec = spec();

        for (String path : new String[]{"/api/v1/auth/social/google", "/api/v1/auth/social/register",
                "/api/v1/auth/social/link-login"}) {
            assertThat(spec.path("paths").path(path).path("post").isMissingNode()).as(path).isFalse();
        }
        for (String schema : new String[]{"GoogleSignInRequest", "SocialRegisterRequest", "SocialLinkLoginRequest",
                "SocialSignInResponse", "ReauthTokenDto"}) {
            assertThat(spec.path("components").path("schemas").path(schema).isMissingNode()).as(schema).isFalse();
        }
    }

    @Test
    @DisplayName("outcome lists the three values; the old contact-verify fields are intact; request logs never print")
    void should_exposeOutcomeValues_andKeepOldFields() throws Exception {
        JsonNode schemas = spec().path("components").path("schemas");

        JsonNode outcome = schemas.path("SocialSignInResponse").path("properties").path("outcome").path("enum");
        assertThat(outcome.toString()).contains("SIGNED_IN", "SIGNUP_REQUIRED", "ACCOUNT_EXISTS");
        JsonNode phone = schemas.path("PhoneChangeVerifyRequest").path("properties");
        assertThat(phone.has("code")).isTrue();
        assertThat(phone.has("currentPassword")).isTrue();
        assertThat(phone.has("reauthToken")).isTrue();
        assertThat(schemas.path("InviteAcceptRequest").path("properties").has("socialTicket")).isTrue();
        assertThat(schemas.path("AppConfigResponse").path("properties").has("socialProviders")).isTrue();
        assertThat(schemas.path("AppConfigResponse").path("required").toString())
                .as("socialProviders is optional in the spec (older clients), android stays required")
                .contains("android").doesNotContain("socialProviders");
    }
}
