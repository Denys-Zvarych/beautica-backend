package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** B673 (D5, AUTH-107) — {@code GET /users/me.hasPassword}: per role, with and without a password, and required in OpenAPI. */
@TestPropertySource(properties = {"springdoc.api-docs.enabled=true", "springdoc.api-docs.path=/api-docs"})
@DisplayName("GET /users/me — hasPassword (B673, D5)")
class UserMeHasPasswordIT extends AbstractIdentityIT {

    @Autowired
    private org.springdoc.webmvc.api.OpenApiWebMvcResource openApiResource;

    @ParameterizedTest(name = "{0} with a password")
    @ValueSource(strings = {"CLIENT", "SALON_OWNER", "SALON_ADMIN", "SALON_MASTER", "INDEPENDENT_MASTER"})
    @DisplayName("a password account has hasPassword = true, for every role")
    void should_beTrue_when_passwordSet(String role) {
        Account account = passwordAccount(role);

        ResponseEntity<String> response = exchangeAs(account.accessToken(), HttpMethod.GET, "/api/v1/users/me", null);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(data(response).at("/hasPassword").isBoolean()).isTrue();
        assertThat(data(response).at("/hasPassword").asBoolean()).isTrue();
    }

    @Test
    @DisplayName("a social-only account has hasPassword = false")
    void should_beFalse_when_noPassword() {
        Account account = googleOnlyAccount();

        ResponseEntity<String> response = exchangeAs(account.accessToken(), HttpMethod.GET, "/api/v1/users/me", null);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(data(response).at("/hasPassword").isBoolean()).isTrue();
        assertThat(data(response).at("/hasPassword").asBoolean()).isFalse();
    }

    @Test
    @DisplayName("hasPassword is a required property of the UserProfileResponse schema")
    void should_beRequired_inOpenApi() throws Exception {
        com.beautica.support.SpringDocWarmup.warm(openApiResource);
        ResponseEntity<String> docs = restTemplate.getForEntity("/api-docs", String.class);

        var schema = objectMapper.readTree(docs.getBody()).at("/components/schemas/UserProfileResponse");

        assertThat(schema.at("/properties/hasPassword").isMissingNode()).isFalse();
        assertThat(schema.at("/required").toString()).contains("hasPassword");
    }
}
