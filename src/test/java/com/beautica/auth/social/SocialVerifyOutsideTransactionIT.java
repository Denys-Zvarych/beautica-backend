package com.beautica.auth.social;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;

import com.beautica.auth.social.apple.AppleAuthClient;
import com.zaxxer.hikari.HikariDataSource;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * B687 (D6, B-P2) — the slow steps of a sign-in or step-up (a JWKS wait inside {@link OidcIdTokenVerifier#verify}, a
 * BCrypt check in {@link PasswordEncoder#matches}, Apple's code exchange) must run with no transaction and no pooled
 * connection on every route.
 */
@DisplayName("Token checks, BCrypt and the Apple exchange run outside any transaction, holding no DB connection (B687)")
class SocialVerifyOutsideTransactionIT extends AbstractAppleIT {

    private static final String TOKEN = "token check";
    private static final String BCRYPT = "PasswordEncoder.matches";
    private static final String EXCHANGE = "Apple code exchange";
    private static final String PHONE_SEND_URL = ME_URL + "/phone/otp/send";
    private static final String PHONE_VERIFY_URL = ME_URL + "/phone/otp/verify";
    private static final String EMAIL_REQUEST_URL = ME_URL + "/email/request-code";
    private static final String EMAIL_VERIFY_URL = ME_URL + "/email/verify";

    private record Seen(String checkpoint, boolean transactionActive, int activeConnections) {
        static Seen free(String checkpoint) {
            return new Seen(checkpoint, false, 0);
        }
    }

    @MockitoSpyBean
    private OidcIdTokenVerifier verifier;

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @MockitoSpyBean
    private AppleAuthClient appleClient;

    @Autowired
    private DataSource dataSource;

    private final List<Seen> seen = new CopyOnWriteArrayList<>();

    @BeforeEach
    void recordStateAtEverySlowStep() throws Exception {
        HikariDataSource hikari = dataSource.unwrap(HikariDataSource.class);
        doAnswer(record(TOKEN, hikari)).when(verifier).verify(anyString(), any(OidcSpec.class));
        doAnswer(record(BCRYPT, hikari)).when(passwordEncoder).matches(any(), any());
        doAnswer(record(EXCHANGE, hikari)).when(appleClient).exchangeCode(anyString(), anyString());
    }

    private Answer<Object> record(String checkpoint, HikariDataSource hikari) {
        return invocation -> {
            seen.add(new Seen(checkpoint, TransactionSynchronizationManager.isActualTransactionActive(),
                    hikari.getHikariPoolMXBean().getActiveConnections()));
            return invocation.callRealMethod();
        };
    }

    private final SoftAssertions routes = new SoftAssertions();

    /**
     * Every {@code expected} checkpoint was reached and every recorded one was free. Collected per route, so one
     * failing route never hides the others.
     */
    private void assertFreeAt(String route, String... expected) {
        routes.assertThat(seen).as(route).extracting(Seen::checkpoint).contains(expected);
        routes.assertThat(seen).as(route).allSatisfy(s -> assertThat(s).isEqualTo(Seen.free(s.checkpoint())));
        seen.clear();
    }

    @Test
    @DisplayName("Google sign-in, Settings link and step-up")
    void should_holdNoConnection_when_googleTokenVerified() {
        Account account = passwordAccount("CLIENT");
        Account noPassword = googleAndAppleAccount();
        seen.clear();

        assertThat200(googleSignIn(googleToken().rs256()));
        assertFreeAt("sign-in", TOKEN);

        assertThat(link(account.accessToken(), googleToken().rs256(), FIXTURE_PASSWORD, null)
                .getStatusCode().value()).isEqualTo(201);
        assertFreeAt("link", TOKEN, BCRYPT);

        assertThat200(unlink(noPassword.accessToken(), "APPLE", null, googleReauth(freshToken(noPassword.sub()))));
        assertFreeAt("step-up", TOKEN);
        routes.assertAll();
    }

    @Test
    @DisplayName("Apple sign-in (identity and exchange tokens), Settings link, step-up and server notification")
    void should_holdNoConnection_when_appleTokenVerified() {
        Account account = passwordAccount("CLIENT");
        Account noPassword = googleAndAppleAccount();
        String appleSub = jdbcTemplate.queryForObject("SELECT subject FROM user_identity WHERE user_id = ? "
                + "AND provider = 'APPLE'", String.class, noPassword.id());
        seen.clear();

        assertThat200(appleSignInOf("apple-" + UUID.randomUUID(), CLIENT_ID, REFRESH_TOKEN));
        assertFreeAt("sign-in", TOKEN, EXCHANGE);

        assertThat(linkApple(account.accessToken(), "apple-" + UUID.randomUUID(), CLIENT_ID,
                REFRESH_TOKEN, FIXTURE_PASSWORD).getStatusCode().value()).isEqualTo(201);
        assertFreeAt("link", TOKEN, BCRYPT, EXCHANGE);

        String proof = com.beautica.auth.social.support.OidcTokenFixture.apple(clock.instant())
                .claim("sub", appleSub).rs256();
        assertThat200(unlink(noPassword.accessToken(), "GOOGLE", null,
                Map.of("provider", "APPLE", "token", proof)));
        assertFreeAt("step-up", TOKEN);

        assertThat200(notify(notification("email-disabled", appleSub).rs256()));
        assertFreeAt("notification", TOKEN);
        routes.assertAll();
    }

    @Test
    @DisplayName("password login and social link-login")
    void should_holdNoConnection_when_loginPasswordChecked() {
        Account account = passwordAccount("CLIENT");
        String ticket = data(googleSignIn(googleToken().claim("email", account.email()).rs256()))
                .at("/socialTicket").asText();
        seen.clear();

        assertThat200(post(LOGIN_URL, Map.of("identifier", account.email(), "password", FIXTURE_PASSWORD)));
        assertFreeAt("/auth/login", BCRYPT);

        assertThat200(post(LINK_LOGIN_URL, Map.of("socialTicket", ticket, "identifier", account.email(),
                "password", FIXTURE_PASSWORD)));
        assertFreeAt("/auth/social/link-login", BCRYPT);
        routes.assertAll();
    }

    @Test
    @DisplayName("phone change verify with a password and with a provider-token step-up")
    void should_holdNoConnection_when_phoneVerifyStepUp() {
        String email = newEmail();
        seedAccount("CLIENT", email, true, newPhone(), FIXTURE_PASSWORD);
        String passwordToken = accessToken(email);
        String phone = newPhone();
        assertThat200(postAs(passwordToken, PHONE_SEND_URL, Map.of("phone", phone)));
        String code = lastCodeSentTo(phone);
        seen.clear();

        assertThat200(postAs(passwordToken, PHONE_VERIFY_URL,
                Map.of("phone", phone, "code", code, "currentPassword", FIXTURE_PASSWORD)));
        assertFreeAt("phone verify, password step-up", BCRYPT);

        Account noPassword = googleAndAppleAccount();
        String other = newPhone();
        assertThat200(postAs(noPassword.accessToken(), PHONE_SEND_URL, Map.of("phone", other)));
        String otherCode = lastCodeSentTo(other);
        seen.clear();

        assertThat200(postAs(noPassword.accessToken(), PHONE_VERIFY_URL, Map.of("phone", other, "code", otherCode,
                "reauthToken", googleReauth(freshToken(noPassword.sub())))));
        assertFreeAt("phone verify, token step-up", TOKEN);
        routes.assertAll();
    }

    @Test
    @DisplayName("notifications email verify with a password and with a provider-token step-up")
    void should_holdNoConnection_when_emailVerifyStepUp() {
        Account account = passwordAccount("CLIENT");
        String email = newEmail();
        assertThat200(postAs(account.accessToken(), EMAIL_REQUEST_URL, Map.of("email", email)));
        String code = mailedCodeTo(email);
        seen.clear();

        assertThat200(postAs(account.accessToken(), EMAIL_VERIFY_URL,
                Map.of("email", email, "code", code, "currentPassword", FIXTURE_PASSWORD)));
        assertFreeAt("email verify, password step-up", BCRYPT);

        Account noPassword = googleAndAppleAccount();
        String other = newEmail();
        assertThat200(postAs(noPassword.accessToken(), EMAIL_REQUEST_URL, Map.of("email", other)));
        String otherCode = mailedCodeTo(other);
        seen.clear();

        assertThat200(postAs(noPassword.accessToken(), EMAIL_VERIFY_URL, Map.of("email", other, "code", otherCode,
                "reauthToken", googleReauth(freshToken(noPassword.sub())))));
        assertFreeAt("email verify, token step-up", TOKEN);
        routes.assertAll();
    }
}
