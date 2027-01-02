package com.beautica.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SwitchedOffAlarm — one ERROR per switch that is off (phase 791 D1)")
class SwitchedOffAlarmTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(SwitchedOffAlarm.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void attach() {
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(logs);
    }

    private List<String> errors() {
        return logs.list.stream().filter(e -> e.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    @ParameterizedTest
    @CsvSource({
            "false, true,  true,  true,  true,  switch, phone_registration_off",
            "true,  false, true,  true,  true,  switch, verified_phone_off",
            "true,  true,  false, true,  true,  fcm,    disabled",
            "true,  true,  true,  false, true,  switch, booking_sms_off",
            "true,  true,  true,  true,  false, switch, google_sign_in_off"
    })
    void should_logOneError_when_oneSwitchIsOff(boolean phoneRegistration, boolean verifiedPhone, boolean push,
                                                boolean bookingSms, boolean google, String service, String reason) {
        new SwitchedOffAlarm(phoneRegistration, verifiedPhone, push, bookingSms, google).check();

        assertThat(errors()).containsExactly(
                "External call failed service=" + service + " op=config http=- reason=" + reason + " to=- detail=-");
    }

    @Test
    @DisplayName("still off at the next run: the ERROR is raised again, not only once")
    void should_logAgain_when_stillOffAtNextRun() {
        SwitchedOffAlarm alarm = new SwitchedOffAlarm(true, true, false, true, true);

        alarm.check();
        alarm.check();

        String line = "External call failed service=fcm op=config http=- reason=disabled to=- detail=-";
        assertThat(errors()).containsExactly(line, line);
    }

    @Test
    @DisplayName("everything on: silent")
    void should_stayQuiet_when_everythingIsOn() {
        new SwitchedOffAlarm(true, true, true, true, true).check();

        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("runs a minute after the start and then every day")
    void should_runAfterStartAndDaily_when_scheduled() throws Exception {
        Scheduled schedule = SwitchedOffAlarm.class.getMethod("check").getAnnotation(Scheduled.class);

        assertThat(schedule.timeUnit()).isEqualTo(TimeUnit.MINUTES);
        assertThat(schedule.initialDelay()).isEqualTo(1);
        assertThat(schedule.fixedDelay()).isEqualTo(24 * 60);
    }
}
