package com.beautica.auth.social;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.auth.social.SocialTokenInvalidException.Reason;
import com.beautica.auth.social.support.OidcTokenFixture;
import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.common.observability.SentryEventCapture;
import com.beautica.common.observability.SettingRefusalAlarm;
import com.beautica.common.observability.WatchState;
import com.beautica.common.security.jwks.JwksKeyCache;
import com.beautica.config.SocialAuthProperties;
import com.beautica.support.MutableTestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.client.RestClient;
import org.springframework.core.task.SyncTaskExecutor;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.spy;

@DisplayName("Google sign-in refusal alarm on watch_state (phase 789 D2, REL-40)")
class GoogleRefusalAlarmIT extends AbstractIntegrationTest {

    private static final Instant NOW = Instant.parse("2027-01-02T10:00:00Z");

    private final MutableTestClock clock = new MutableTestClock(NOW);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(SettingRefusalAlarm.class);
    private final OidcIdTokenVerifier oidc = spy(new OidcIdTokenVerifier());

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    private GoogleTokenVerifier verifier(boolean enabled) {
        SocialAuthProperties properties = new SocialAuthProperties(
                new SocialAuthProperties.Google(enabled, OidcTokenFixture.GOOGLE_CLIENT_ID,
                        SocialAuthProperties.GOOGLE_JWKS_URL),
                SocialAuthProperties.Apple.off(), Duration.ofMinutes(10), Duration.ofMinutes(5),
                Duration.ofMinutes(15), 5, "", "", 1, false, false);
        JwksKeyCache keys = new JwksKeyCache("google", () -> JwksKeyCache.Fetched.withoutMaxAge(
                Map.of(OidcTokenFixture.KID, OidcTokenFixture.publicKey())), JwksKeyCache.Options.cacheControl(),
                clock);
        return new GoogleTokenVerifier(oidc, properties, clock, keys,
                new SettingRefusalAlarm(new WatchState(jdbcTemplate, new SyncTaskExecutor()), clock));
    }

    private GoogleTokenVerifier verifier() {
        return verifier(true);
    }

    private static String good() {
        return OidcTokenFixture.google(NOW).rs256();
    }

    private static String otherClient() {
        return OidcTokenFixture.google(NOW).claim("aud", "another-app.apps.googleusercontent.com").rs256();
    }

    private void refuse(String token, int times) {
        for (int i = 0; i < times; i++) {
            assertThatThrownBy(() -> verifier().verify(token)).isInstanceOf(SocialTokenInvalidException.class);
        }
    }

    private List<ILoggingEvent> errors() {
        return List.copyOf(logs.list).stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Reason.class)
    void should_alarmOnlyForAudienceAndIssuer_when_refusedFiveTimes(Reason reason) {
        doThrow(new SocialTokenInvalidException(reason)).when(oidc).verify(anyString(), any());
        boolean ours = reason == Reason.AUD || reason == Reason.ISS;

        refuse("jwt", 4);
        assertThat(errors()).isEmpty();
        refuse("jwt", 1);

        assertThat(errors()).hasSize(ours ? 1 : 0);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM watch_state WHERE name LIKE 'google%'", Integer.class) > 0)
                .isEqualTo(ours);
    }

    @Test
    @DisplayName("five tokens for another client: one ERROR with the fixed line")
    void should_alarmWithFixedWords_when_fiveTokensForAnotherClient() {
        refuse(otherClient(), 6);

        assertThat(errors()).singleElement().satisfies(e -> assertThat(e.getFormattedMessage())
                .isEqualTo("External call failed service=google op=verify http=- reason=wrong_client to=- "
                        + "detail=streak=5"));
    }

    @Test
    @DisplayName("a success in sign-in or linking, and one in the step-up check, each start the count again")
    void should_startAgain_when_signInLinkOrStepUpSucceeds() {
        refuse(otherClient(), 4);
        verifier().verify(good());
        refuse(otherClient(), 4);
        verifier().verifyForReauth(good());
        refuse(otherClient(), 4);

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("the step-up check counts its own refusals too")
    void should_count_when_stepUpRefused() {
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> verifier().verifyForReauth(otherClient()))
                    .isInstanceOf(SocialTokenInvalidException.class);
        }

        assertThat(errors()).hasSize(1);
    }

    @Test
    @DisplayName("Google off: nothing is counted")
    void should_notCount_when_providerOff() {
        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> verifier(false).verify(otherClient()))
                    .isInstanceOf(SocialTokenInvalidException.class);
        }

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM watch_state WHERE name LIKE 'google%'", Integer.class)).isZero();
        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("one Sentry event with both tags")
    void should_sendOneTaggedSentryEvent_when_limitReached() {
        try (SentryEventCapture sentry = SentryEventCapture.attach(logger)) {
            refuse(otherClient(), 8);

            assertThat(sentry.forwarded()).singleElement().satisfies(event -> {
                assertThat(event.getTag(ExternalCallFailure.TAG_SERVICE)).isEqualTo("google");
                assertThat(event.getTag(ExternalCallFailure.TAG_REASON)).isEqualTo("wrong_client");
                assertThat(event.getRequest()).isNull();
            });
        }
    }

    @ParameterizedTest(name = "{0}: the caller gets the verifier's own refusal")
    @EnumSource(Reason.class)
    void should_passTheRefusalOnUnchanged_when_counted(Reason reason) {
        SocialTokenInvalidException raised = new SocialTokenInvalidException(reason);
        doThrow(raised).when(oidc).verify(anyString(), any());

        for (int i = 0; i < 6; i++) {
            assertThatThrownBy(() -> verifier().verify("jwt")).isSameAs(raised);
        }
    }

    @Test
    @DisplayName("the constructor Spring uses hands the alarm on: five refused tokens raise it")
    void should_countThroughTheSpringConstructor() {
        doThrow(new SocialTokenInvalidException(Reason.AUD)).when(oidc).verify(anyString(), any());
        @SuppressWarnings("unchecked")
        ObjectProvider<SettingRefusalAlarm> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable())
                .thenReturn(new SettingRefusalAlarm(new WatchState(jdbcTemplate, new SyncTaskExecutor()), clock));
        SocialAuthProperties properties = new SocialAuthProperties(
                new SocialAuthProperties.Google(true, OidcTokenFixture.GOOGLE_CLIENT_ID,
                        SocialAuthProperties.GOOGLE_JWKS_URL),
                SocialAuthProperties.Apple.off(), Duration.ofMinutes(10), Duration.ofMinutes(5),
                Duration.ofMinutes(15), 5, "", "", 1, false, false);
        GoogleTokenVerifier spring = new GoogleTokenVerifier(oidc, properties, RestClient.builder(), clock, provider);

        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> spring.verify("jwt")).isInstanceOf(SocialTokenInvalidException.class);
        }

        assertThat(errors()).hasSize(1);
    }
}
