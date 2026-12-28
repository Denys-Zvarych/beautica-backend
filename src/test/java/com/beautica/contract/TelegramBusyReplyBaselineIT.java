package com.beautica.contract;

import com.beautica.AbstractIntegrationTest;
import com.beautica.config.TestSecurityConfig;
import com.beautica.notification.telegram.link.TelegramLinkService;
import com.beautica.notification.telegram.link.TelegramLinkTestSupport;
import com.beautica.notification.telegram.webhook.TelegramWebhookTestSupport;
import com.beautica.support.HeldDbLock;
import com.beautica.support.MutableTestClock;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static com.beautica.notification.telegram.link.TelegramLinkTestSupport.GUEST_PHONE;
import static com.beautica.notification.telegram.link.TelegramLinkTestSupport.T0;
import static org.assertj.core.api.Assertions.assertThat;

/** Phase 704 — {@code TelegramUpdateHandler}: a real {@code lock_timeout} on {@code /start} is answered «try again». */
@Import({TestSecurityConfig.class, TelegramLinkTestSupport.ClockConfig.class})
@TestPropertySource(properties = {
        TelegramLinkTestSupport.BOT_USERNAME_PROPERTY,
        "app.telegram.enabled=true",
        "app.telegram.mode=capture",
        "app.telegram.webhook-secret=" + TelegramBusyReplyBaselineIT.SECRET})
@Timeout(value = 60, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("Phase 704 — Telegram webhook answers a lock timeout with «try again»")
class TelegramBusyReplyBaselineIT extends AbstractIntegrationTest {

    static final String SECRET = "it-webhook-secret-0123456789abcdef0123456789abcdef0123456789abcdefzz";
    private static final long CHAT = 7_040_000_002L;

    @Autowired private TestRestTemplate restTemplate;
    @Autowired private TelegramLinkService linkService;
    @Autowired private MutableTestClock clock;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private DataSource dataSource;

    @Test
    @DisplayName("/start while the chat's claim lock is held: 200 with the «try again» reply, token still unclaimed")
    void should_replyTryAgain_when_claimLockHeld() throws Exception {
        clock.set(T0);
        TelegramLinkTestSupport links = new TelegramLinkTestSupport(jdbcTemplate, passwordEncoder);
        String token = TelegramLinkTestSupport.rawToken(
                linkService.issueForBooking(links.guestBooking(GUEST_PHONE), GUEST_PHONE));
        Object tryAgain = ReflectionTestUtils.getField(
                Class.forName("com.beautica.notification.telegram.webhook.TelegramBotReplies"), "TRY_AGAIN");

        long started;
        ResponseEntity<String> response;
        try (HeldDbLock ignored = HeldDbLock.telegramChatClaimLock(dataSource, CHAT)) {
            started = System.nanoTime();
            response = new TelegramWebhookTestSupport(restTemplate)
                    .post(TelegramWebhookTestSupport.text(CHAT, "/start " + token), SECRET, "198.51.100.74");
        }

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(2_500));
        assertThat(response.getStatusCode()).as("body=%s", response.getBody()).isEqualTo(HttpStatus.OK);
        JsonNode body = objectMapper.readTree(response.getBody());
        assertThat(body.path("method").asText()).isEqualTo("sendMessage");
        assertThat(body.path("chat_id").asLong()).isEqualTo(CHAT);
        assertThat(body.path("text").asText()).isEqualTo(tryAgain);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM telegram_link_tokens "
                + "WHERE claimed_chat_id IS NOT NULL", Integer.class)).isZero();
    }
}
