package com.beautica.config.appcheck;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.common.observability.ExternalCallFailure;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AppCheckLogOnlyAlarm — the prod LOG_ONLY alarm (B514, AUTH-54, phase 793 D6)")
class AppCheckLogOnlyAlarmTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(AppCheckLogOnlyAlarm.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attachAppender() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
    }

    @Test
    @DisplayName("one ERROR, service app-check reason log_only, with the detail and the way back")
    void should_logError_when_raised() {
        new AppCheckLogOnlyAlarm().raise("last_ok=never passed=0 missing=android:abcdef");

        assertThat(appender.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.ERROR);
            assertThat(event.getFormattedMessage()).isEqualTo("External call failed service=app-check op=proof "
                    + "http=- reason=log_only to=- detail=ENFORCE only if last_ok is newer than the repair; "
                    + "last_ok=never passed=0 missing=android:abcdef");
            assertThat(event.getMDCPropertyMap())
                    .containsEntry(ExternalCallFailure.TAG_SERVICE, "app-check")
                    .containsEntry(ExternalCallFailure.TAG_REASON, "log_only");
        });
    }
}
