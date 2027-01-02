package com.beautica.notification.telegram.account;

import com.beautica.AbstractIntegrationTest;
import com.beautica.booking.domain.CancelTokenHasher;
import com.beautica.config.TestSecurityConfig;
import com.beautica.notification.telegram.TelegramMessenger;
import com.beautica.notification.telegram.link.ClaimResult;
import com.beautica.notification.telegram.link.IssuedLink;
import com.beautica.notification.telegram.link.TelegramLinkTestSupport;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 772 — one Spring context for the service-level account-link ITs; the Bot API is a mock. */
@Import({TestSecurityConfig.class, TelegramLinkTestSupport.ClockConfig.class})
@TestPropertySource(properties = {
        TelegramLinkTestSupport.BOT_USERNAME_PROPERTY,
        "app.telegram.enabled=true",
        "app.telegram.mode=capture",
        "app.telegram.webhook-secret=it-webhook-secret-0123456789abcdef0123456789abcdef0123456789abcdefzz",
        TelegramAccountTestSupport.ROLES_PROPERTY})
abstract class AbstractTelegramAccountIT extends AbstractIntegrationTest {

    @Autowired protected TelegramAccountLinkService accountLinks;
    @Autowired protected TelegramAccountSendRules sendRules;
    @Autowired protected MutableTestClock clock;
    @Autowired protected PasswordEncoder passwordEncoder;
    @MockitoBean protected TelegramMessenger telegram;

    protected TelegramAccountTestSupport data;

    @BeforeEach
    void setUpAccountData() {
        // Booking rows are placed with the database NOW().
        clock.set(Instant.now());
        data = new TelegramAccountTestSupport(jdbcTemplate, passwordEncoder);
    }

    protected IssuedLink issue(TelegramAccountTestSupport.Attached attached) {
        var page = accountLinks.offeredPage(CancelTokenHasher.hash(attached.cancelToken())).orElseThrow();
        return accountLinks.issueForBookingPage(page).orElseThrow();
    }

    protected String issueRaw(TelegramAccountTestSupport.Attached attached) {
        return TelegramAccountTestSupport.rawToken(issue(attached).url());
    }

    protected AccountProof share(TelegramAccountTestSupport.Client client, long chat) {
        return accountLinks.proveContact(chat, client.contact(), chat, chat).orElseThrow();
    }

    /** Start + own contact share. */
    protected AccountProof connect(TelegramAccountTestSupport.Client client,
                                   TelegramAccountTestSupport.Attached attached, long chat) {
        assertThat(accountLinks.claim(issueRaw(attached), chat).result()).isEqualTo(ClaimResult.CLAIMED);
        AccountProof proof = share(client, chat);
        assertThat(proof.result()).isEqualTo(AccountProof.Result.LINKED);
        return proof;
    }
}
