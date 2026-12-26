package com.beautica.auth.social;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Social entities never serialise the provider subject or the sealed Apple token (B687, D12)")
class UserIdentityJsonTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");
    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());

    @Test
    @DisplayName("UserIdentity")
    void should_omitSubjectAndToken_when_identitySerialised() {
        UserIdentity identity = UserIdentity.link(UUID.randomUUID(), SocialProvider.APPLE, "secret-sub", "a@b.c",
                true, false, new byte[] {9, 9}, "client", NOW);

        JsonNode json = mapper.valueToTree(identity);

        assertThat(json.has("subject")).isFalse();
        assertThat(json.has("appleRefreshTokenEnc")).isFalse();
        assertThat(json.path("provider").asText()).isEqualTo("APPLE");
    }

    @Test
    @DisplayName("SocialSignupTicket")
    void should_omitSubjectAndToken_when_ticketSerialised() {
        SocialSignupTicket ticket = SocialSignupTicket.signup("hash",
                new SocialTicketIdentity(SocialProvider.APPLE, "secret-sub", "a@b.c", true, false, "A", "B",
                        new byte[] {9}, "client"), NOW, NOW.plusSeconds(60));

        JsonNode json = mapper.valueToTree(ticket);

        assertThat(json.has("subject")).isFalse();
        assertThat(json.has("appleRefreshTokenEnc")).isFalse();
        assertThat(json.path("provider").asText()).isEqualTo("APPLE");
    }
}
