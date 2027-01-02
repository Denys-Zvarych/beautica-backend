package com.beautica.auth.phoneotp;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.auth.registration.AbstractPhoneIdentityIT;
import com.beautica.common.observability.WatchState;
import com.beautica.notification.sms.SmsDeliveryException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * Phase 788 — the rows the alarm reads are written by the real endpoints here, never by hand, so a change in how a
 * code row is written cannot make the alarm wrong while the tests stay green.
 */
@DisplayName("OtpFunnelMonitor none_confirmed over real endpoints (phase 788)")
class OtpFunnelMonitorIT extends AbstractPhoneIdentityIT {

    @Autowired
    private PhoneOtpRepository repository;

    @Autowired
    private WatchState watchState;

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger = (Logger) LoggerFactory.getLogger(OtpFunnelMonitor.class);

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    private long errors() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).count();
    }

    /** One 10-min run, {@code later} after now: the codes just sent are by then old enough to count. */
    private void runMonitor(Duration later) {
        new OtpFunnelMonitor(new SimpleMeterRegistry(), repository, watchState,
                Clock.offset(Clock.systemUTC(), later)).evaluate();
    }

    private void assertRead(long numbers, long confirmed) {
        Instant now = Instant.now();
        var recent = repository.recentNumbers(now.minus(Duration.ofHours(24)), now.plusSeconds(60), 3);
        assertThat(recent.getNumbers()).as("numbers").isEqualTo(numbers);
        assertThat(recent.getConfirmed()).as("confirmed").isEqualTo(confirmed);
    }

    private static void assertStatus(ResponseEntity<String> response, int status) {
        assertThat(response.getStatusCode().value()).as("body: %s", response.getBody()).isEqualTo(status);
    }

    @Test
    @DisplayName("Read confirmed when code sent and typed over http")
    void should_readConfirmed_when_codeSentAndTypedOverHttp() {
        String phone = newPhone();

        ticketFor(phone);

        assertRead(1, 1);
    }

    @Test
    @DisplayName("Read confirmed when right code answers409 for existing account")
    void should_readConfirmed_when_rightCodeAnswers409ForExistingAccount() {
        String phone = newPhone();
        seedUser("CLIENT", null, false, phone, null);
        assertStatus(sendCode(phone), 200);

        assertStatus(verifyCode(phone, lastCodeSentTo(phone)), 409);

        assertRead(1, 1);
    }

    @Test
    @DisplayName("Read not confirmed when code burnt by five wrong tries")
    void should_readNotConfirmed_when_codeBurntByFiveWrongTries() {
        String phone = newPhone();
        assertStatus(sendCode(phone), 200);
        String wrong = lastCodeSentTo(phone).equals("000000") ? "111111" : "000000";

        for (int i = 0; i < PhoneOtp.MAX_VERIFY_ATTEMPTS; i++) {
            verifyCode(phone, wrong);
        }

        assertThat(jdbcTemplate.queryForObject("SELECT used FROM phone_otps WHERE phone = ?", Boolean.class, phone))
                .isTrue();
        assertRead(1, 0);
    }

    @Test
    @DisplayName("Ignore row when provider refuses the send")
    void should_ignoreRow_when_providerRefusesTheSend() {
        String phone = newPhone();
        doThrow(new SmsDeliveryException("provider down")).when(otpSmsSender).send(eq(phone), anyString());

        assertStatus(sendCode(phone), 503);

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM phone_otps WHERE phone = ?", Integer.class,
                phone)).isOne();
        assertRead(0, 0);
    }

    @Test
    @DisplayName("Ignore row when password reset for unknown number takes a silent slot")
    void should_ignoreRow_when_passwordResetForUnknownNumberTakesASilentSlot() {
        String phone = newPhone();

        assertStatus(post("/api/v1/auth/forgot-password", Map.of("identifier", phone)), 200);

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM phone_otps WHERE phone = ?", Integer.class,
                phone)).isOne();
        assertRead(0, 0);
    }

    @Test
    @DisplayName("Read confirmed when password reset code typed over http")
    void should_readConfirmed_when_passwordResetCodeTypedOverHttp() {
        String phone = newPhone();
        seedUser("CLIENT", null, false, phone, null);
        assertStatus(post("/api/v1/auth/forgot-password", Map.of("identifier", phone)), 200);
        assertRead(1, 0);

        assertStatus(post("/api/v1/auth/verify-password-reset-otp",
                Map.of("identifier", phone, "code", lastCodeSentTo(phone))), 200);

        assertRead(1, 1);
    }

    @Test
    @DisplayName("Alert once per six hours when three numbers only ask")
    void should_alertOncePerSixHours_when_threeNumbersOnlyAsk() {
        assertStatus(sendCode(newPhone()), 200);
        assertStatus(sendCode(newPhone()), 200);
        assertStatus(sendCode(newPhone()), 200);

        runMonitor(Duration.ZERO);
        assertThat(errors()).as("codes younger than 20 min").isZero();
        Duration first = Duration.ofMinutes(21);
        runMonitor(first);
        assertThat(errors()).isOne();
        runMonitor(first.plusHours(6).minusMinutes(10));
        assertThat(errors()).as("one run before the cooldown ends").isOne();
        runMonitor(first.plusHours(6).plusSeconds(1));
        assertThat(errors()).as("cooldown over").isEqualTo(2);
    }
}
