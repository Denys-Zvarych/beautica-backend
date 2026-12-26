package com.beautica.auth.phoneotp;

import com.beautica.auth.phoneotp.PhoneOtpAttemptRecorder.Reservation;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("PhoneOtpAttemptRecorder.reserveAttempt — unit")
class PhoneOtpAttemptRecorderTest {

    private static final long OTP_ID = 5L;
    private static final int CAP = 5;

    @Mock private JdbcTemplate jdbc;
    private PhoneOtpAttemptRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = new PhoneOtpAttemptRecorder(jdbc, new SimpleMeterRegistry());
    }

    @Test
    @DisplayName("should_returnReserved_when_oneRowUpdated")
    void should_returnReserved_when_oneRowUpdated() {
        when(jdbc.update(eq(PhoneOtpAttemptRecorder.RESERVE_SQL), eq(OTP_ID), eq(CAP))).thenReturn(1);

        Reservation result = recorder.reserveAttempt(OTP_ID, CAP);

        assertThat(result).isEqualTo(Reservation.RESERVED);
    }

    @Test
    @DisplayName("should_returnRefused_when_noRowUpdated")
    void should_returnRefused_when_noRowUpdated() {
        when(jdbc.update(eq(PhoneOtpAttemptRecorder.RESERVE_SQL), eq(OTP_ID), eq(CAP))).thenReturn(0);

        Reservation result = recorder.reserveAttempt(OTP_ID, CAP);

        assertThat(result).isEqualTo(Reservation.REFUSED);
    }

    static Stream<DataAccessException> dataAccessFailures() {
        return Stream.of(
                new QueryTimeoutException("statement timeout"),
                new CannotGetJdbcConnectionException("pool busy", new SQLException("no connection")));
    }

    @ParameterizedTest
    @MethodSource("dataAccessFailures")
    @DisplayName("should_returnUnavailable_when_dataAccessExceptionThrown")
    void should_returnUnavailable_when_dataAccessExceptionThrown(DataAccessException failure) {
        when(jdbc.update(eq(PhoneOtpAttemptRecorder.RESERVE_SQL), anyLong(), anyInt())).thenThrow(failure);

        Reservation result = recorder.reserveAttempt(OTP_ID, CAP);

        assertThat(result).isEqualTo(Reservation.UNAVAILABLE);
    }
}
