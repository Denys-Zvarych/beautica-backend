package com.beautica.notification.telegram.account;

import com.beautica.AbstractIntegrationTest;
import com.beautica.support.SpringDocWarmup;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = {
        "springdoc.api-docs.enabled=true",
        "springdoc.api-docs.path=/api-docs"
})
@DisplayName("/api-docs — the Telegram switch contract (phase 772 D23)")
class AccountTelegramApiDocsContractIT extends AbstractIntegrationTest {

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private OpenApiWebMvcResource openApiResource;

    private JsonNode spec() throws Exception {
        SpringDocWarmup.warm(openApiResource);
        return objectMapper.readTree(restTemplate.getForEntity("/api-docs", String.class).getBody());
    }

    @Test
    @DisplayName("the three operation ids")
    void should_nameTheThreeOperations_when_specIsGenerated() throws Exception {
        JsonNode paths = spec().path("paths");
        JsonNode own = paths.path("/api/v1/users/me/telegram");

        assertThat(own.path("get").path("operationId").asText()).isEqualTo("getMyTelegram");
        assertThat(own.path("delete").path("operationId").asText()).isEqualTo("switchOffMyTelegram");
        assertThat(paths.path("/api/v1/users/me/telegram/link-token").path("post").path("operationId").asText())
                .isEqualTo("issueMyTelegramLinkToken");
    }

    @Test
    @DisplayName("url and expiresAt are nullable, alreadyLinked is not")
    void should_markUrlAndExpiryNullable_when_specIsGenerated() throws Exception {
        JsonNode properties = spec().path("components").path("schemas").path("AccountTelegramLinkResponse")
                .path("properties");

        for (String name : new String[] {"url", "expiresAt"}) {
            JsonNode property = properties.path(name);
            assertThat(property.path("nullable").asBoolean() || property.path("type").toString().contains("\"null\""))
                    .as("%s nullable: %s", name, property).isTrue();
        }
        assertThat(properties.path("alreadyLinked").toString()).contains("boolean").doesNotContain("null");
    }

    @Test
    @DisplayName("the start token never reaches toString")
    void should_hideUrl_when_printed() {
        var response = new AccountTelegramLinkResponse("https://t.me/bot?start=acc_secret", Instant.EPOCH, false);

        assertThat(response.toString()).doesNotContain("acc_secret").doesNotContain("t.me");
    }
}
