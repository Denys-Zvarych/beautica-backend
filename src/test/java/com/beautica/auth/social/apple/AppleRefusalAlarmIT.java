package com.beautica.auth.social.apple;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.social.OidcIdTokenVerifier;
import com.beautica.auth.social.SocialTokenInvalidException;
import com.beautica.auth.social.SocialTokenInvalidException.Reason;
import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.common.observability.SettingRefusalAlarm;
import com.beautica.common.observability.WatchState;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.config.SocialAuthProperties;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.client.RestClient;
import org.springframework.core.task.SyncTaskExecutor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("Apple sign-in refusal alarm on watch_state (phase 789 D2, REL-40)")
class AppleRefusalAlarmIT extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2027-01-02T10:00:00Z");
    private static final String SECOND_ID = "app.beautica.second";

    private final MutableTestClock clock = new MutableTestClock(NOW);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(SettingRefusalAlarm.class);

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    private AppleTokenVerifier verifier(List<String> clientIds) {
        SocialAuthProperties properties = properties(clientIds);
        JwksKeyCache keys = new JwksKeyCache("apple", () -> JwksKeyCache.Fetched.withoutMaxAge(
                Map.of(OidcTokenFixture.KID, OidcTokenFixture.publicKey())), JwksKeyCache.Options.cacheControl(),
                clock);
        return new AppleTokenVerifier(new OidcIdTokenVerifier(), properties, clock, keys, alarm());
    }

    private SettingRefusalAlarm alarm() {
        return new SettingRefusalAlarm(new WatchState(jdbcTemplate, new SyncTaskExecutor()), clock);
    }

    private static SocialAuthProperties properties(List<String> clientIds) {
        SocialAuthProperties properties = mock(SocialAuthProperties.class);
        // A mock: a switched-on Apple record insists on a real private key, which verification never reads.
        SocialAuthProperties.Apple apple = mock(SocialAuthProperties.Apple.class);
        when(apple.enabled()).thenReturn(true);
        when(apple.clientIds()).thenReturn(clientIds);
        when(properties.apple()).thenReturn(apple);
        when(properties.maxTokenAge()).thenReturn(Duration.ofMinutes(10));
        when(properties.reauthMaxAge()).thenReturn(Duration.ofMinutes(5));
        return properties;
    }

    private AppleTokenVerifier verifier() {
        return verifier(List.of(OidcTokenFixture.APPLE_CLIENT_ID, SECOND_ID));
    }

    private static String token(String audience) {
        return OidcTokenFixture.apple(NOW).claim("aud", audience).rs256();
    }

    private void refuse(int times) {
        for (int i = 0; i < times; i++) {
            assertThatThrownBy(() -> verifier().verifyForReauth(token("app.other")))
                    .isInstanceOf(SocialTokenInvalidException.class);
        }
    }

    private long errors() {
        return List.copyOf(logs.list).stream().filter(e -> e.getLevel() == Level.ERROR).count();
    }

    @Test
    @DisplayName("five tokens for another app: one ERROR service=apple")
    void should_alarm_when_fiveTokensForAnotherApp() {
        refuse(4);
        assertThat(errors()).isZero();

        refuse(2);

        assertThat(errors()).isEqualTo(1);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("External call failed service=apple op=verify http=- reason=wrong_client to=- "
                        + "detail=streak=5");
    }

    @Test
    @DisplayName("a token of the second client id is a success: nothing counted by the first miss, the streak resets")
    void should_countAsSuccess_when_tokenBelongsToTheSecondClientId() {
        refuse(4);

        verifier().verifyForReauth(token(SECOND_ID));
        refuse(4);

        assertThat(errors()).isZero();
        assertThat(jdbcTemplate.queryForObject("SELECT streak FROM watch_state WHERE name = 'apple:wrong_client'",
                Integer.class)).isEqualTo(4);
    }

    @Test
    @DisplayName("the sign-in path and the code-exchange path count too")
    void should_count_when_signInAndExchangeRefused() {
        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> verifier().verify(token("app.other"), "nonce"))
                    .isInstanceOf(SocialTokenInvalidException.class);
        }
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> verifier().verifyExchangeToken(token("app.other"), SECOND_ID))
                    .isInstanceOf(SocialTokenInvalidException.class);
        }

        assertThat(errors()).isEqualTo(1);
    }

    @Test
    @DisplayName("no client id configured: every token is refused without being checked, nothing is counted")
    void should_notCount_when_noClientIdConfigured() {
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> verifier(List.of()).verifyForReauth("garbage"))
                    .isInstanceOf(SocialTokenInvalidException.class);
        }

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM watch_state WHERE name LIKE 'apple%'", Integer.class)).isZero();
    }

    @Test
    @DisplayName("D4: Apple's notifications count neither as refusals nor as a success that resets the streak")
    void should_leaveTheStreakAlone_when_notificationRefusedOrAccepted() {
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> verifier().verifyNotification(token("app.other")))
                    .isInstanceOf(SocialTokenInvalidException.class);
        }
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM watch_state WHERE name LIKE 'apple%'",
                Integer.class)).isZero();

        refuse(4);
        verifier().verifyNotification(
                OidcTokenFixture.apple(NOW).without("sub").without("exp").rs256());
        refuse(1);

        assertThat(errors()).isEqualTo(1);
    }

    @Test
    @DisplayName("the constructor Spring uses hands the alarm on: five refused tokens raise it")
    void should_countThroughTheSpringConstructor() {
        OidcIdTokenVerifier oidc = mock(OidcIdTokenVerifier.class);
        when(oidc.verify(anyString(), any())).thenThrow(new SocialTokenInvalidException(Reason.AUD));
        @SuppressWarnings("unchecked")
        ObjectProvider<SettingRefusalAlarm> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(alarm());
        SocialAuthProperties properties = properties(List.of(OidcTokenFixture.APPLE_CLIENT_ID));
        when(properties.apple().jwksUrl()).thenReturn("https://appleid.apple.com/auth/keys");
        AppleTokenVerifier spring = new AppleTokenVerifier(oidc, properties, RestClient.builder(), clock, provider);

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> spring.verifyForReauth("jwt")).isInstanceOf(SocialTokenInvalidException.class);
        }

        assertThat(errors()).isEqualTo(1);
    }
}
