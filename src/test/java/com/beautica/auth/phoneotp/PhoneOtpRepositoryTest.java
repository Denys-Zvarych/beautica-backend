package com.beautica.auth.phoneotp;

import com.beautica.AbstractIntegrationTest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 788 (D2-D4) — {@link PhoneOtpRepository#recentNumbers} on real PostgreSQL. */
@DisplayName("PhoneOtpRepository.recentNumbers — how code rows are read (phase 788)")
class PhoneOtpRepositoryTest extends AbstractIntegrationTest {

    private static final String A = "+380671000001";
    private static final String B = "+380671000002";
    private static final String C = "+380671000003";
    private static final String D = "+380671000004";

    @Autowired
    private PhoneOtpRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    private final Instant now = Instant.now();

    private void code(String phone, String purpose, int minutesAgo, boolean used, int attempts, int failed) {
        Instant created = now.minus(Duration.ofMinutes(minutesAgo));
        jdbc.update("INSERT INTO phone_otps (phone, code_hash, purpose, created_at, expires_at, used, attempts, "
                        + "failed_attempts) VALUES (?, repeat('a', 64), ?, ?, ?, ?, ?, ?)",
                phone, purpose, Timestamp.from(created), Timestamp.from(created.plus(Duration.ofMinutes(10))),
                used, attempts, failed);
    }

    private void unanswered(String phone, int minutesAgo) {
        code(phone, "REGISTRATION", minutesAgo, false, 0, 0);
    }

    private void confirmed(String phone, int minutesAgo) {
        code(phone, "REGISTRATION", minutesAgo, true, 1, 0);
    }

    private void assertRead(long numbers, long confirmed) {
        var recent = repository.recentNumbers(now.minus(Duration.ofHours(24)), now.minus(Duration.ofMinutes(20)), 3);
        assertThat(recent.getNumbers()).as("numbers").isEqualTo(numbers);
        assertThat(recent.getConfirmed()).as("confirmed").isEqualTo(confirmed);
    }

    @Test
    @DisplayName("Count two numbers when only two asked")
    void should_countTwoNumbers_when_onlyTwoAsked() {
        unanswered(A, 30);
        unanswered(B, 40);

        assertRead(2, 0);
    }

    @Test
    @DisplayName("Count three unconfirmed when three numbers only asked")
    void should_countThreeUnconfirmed_when_threeNumbersOnlyAsked() {
        unanswered(A, 30);
        unanswered(B, 40);
        unanswered(C, 50);

        assertRead(3, 0);
    }

    @Test
    @DisplayName("Count one number when it has five codes")
    void should_countOneNumber_when_itHasFiveCodes() {
        for (int i = 0; i < 5; i++) {
            unanswered(A, 30 + i);
        }

        assertRead(1, 0);
    }

    @Test
    @DisplayName("Count confirmed when newest of three confirmed")
    void should_countConfirmed_when_newestOfThreeConfirmed() {
        confirmed(A, 30);
        unanswered(B, 40);
        unanswered(C, 50);

        assertRead(3, 1);
    }

    @Test
    @DisplayName("Drop old success when three newer numbers did not confirm")
    void should_dropOldSuccess_when_threeNewerNumbersDidNotConfirm() {
        confirmed(D, 120);
        unanswered(A, 30);
        unanswered(B, 40);
        unanswered(C, 50);

        assertRead(3, 0);
    }

    @ParameterizedTest(name = "used={0} attempts={1} failed={2} -> numbers={3} confirmed={4}")
    @CsvSource({
            "true,  1, 0, 1, 1",   // confirmed
            "false, 1, 0, 1, 1",   // right code, the caller rolled back (409)
            "false, 3, 2, 1, 1",   // two wrong, then the right one
            "false, 0, 0, 1, 0",   // sent, never typed
            "false, 2, 2, 1, 0",   // wrong codes only
            "true,  5, 5, 1, 0",   // burnt by five wrong tries
            "true,  0, 0, 0, 0"})  // never sent, refused by the provider, or replaced
    void should_readRow_when_inEachStateOfD3(boolean used, int attempts, int failed, long numbers, long confirmed) {
        code(A, "REGISTRATION", 30, used, attempts, failed);

        assertRead(numbers, confirmed);
    }

    @Test
    @DisplayName("Count confirmed when one of two purposes confirmed")
    void should_countConfirmed_when_oneOfTwoPurposesConfirmed() {
        confirmed(A, 60);
        code(A, "GUEST_BOOKING", 30, false, 0, 0);

        assertRead(1, 1);
    }

    @Test
    @DisplayName("Read newest code when confirmed code was followed by unanswered one")
    void should_readNewestCode_when_confirmedCodeWasFollowedByUnansweredOne() {
        confirmed(A, 60);
        unanswered(A, 30);

        assertRead(1, 0);
    }

    @Test
    @DisplayName("Count confirmed when wrong code was replaced by confirmed one")
    void should_countConfirmed_when_wrongCodeWasReplacedByConfirmedOne() {
        code(A, "REGISTRATION", 60, true, 1, 1);
        confirmed(A, 30);

        assertRead(1, 1);
    }

    @Test
    @DisplayName("Keep older sent code when newest was refused by provider")
    void should_keepOlderSentCode_when_newestWasRefusedByProvider() {
        unanswered(A, 40);
        code(A, "REGISTRATION", 30, true, 0, 0);

        assertRead(1, 0);
    }

    @Test
    @DisplayName("Leave out fresh code when younger than twenty minutes")
    void should_leaveOutFreshCode_when_youngerThanTwentyMinutes() {
        unanswered(A, 19);
        unanswered(B, 21);

        assertRead(1, 0);
    }

    @Test
    @DisplayName("Leave out old code when older than a day")
    void should_leaveOutOldCode_when_olderThanADay() {
        unanswered(A, 24 * 60 - 1);
        unanswered(B, 24 * 60 + 1);

        assertRead(1, 0);
    }

    private void threeOthersUnanswered() {
        unanswered(B, 30);
        unanswered(C, 40);
        unanswered(D, 50);
    }

    @Test
    @DisplayName("Count fresh confirmed when three older numbers did not confirm")
    void should_countFreshConfirmed_when_threeOlderNumbersDidNotConfirm() {
        confirmed(A, 5);
        threeOthersUnanswered();

        assertRead(3, 1);
    }

    @Test
    @DisplayName("Count fresh confirmed when right code was rolled back by409")
    void should_countFreshConfirmed_when_rightCodeWasRolledBackBy409() {
        code(A, "REGISTRATION", 5, false, 1, 0);
        threeOthersUnanswered();

        assertRead(3, 1);
    }

    @Test
    @DisplayName("Drop confirmed when three newer numbers did not confirm")
    void should_dropConfirmed_when_threeNewerNumbersDidNotConfirm() {
        confirmed(A, 25);
        unanswered(B, 21);
        unanswered(C, 22);
        unanswered(D, 23);

        assertRead(3, 0);
    }

    @Test
    @DisplayName("Count confirmed when old code unanswered and fresh one confirmed")
    void should_countConfirmed_when_oldCodeUnansweredAndFreshOneConfirmed() {
        unanswered(A, 40);
        confirmed(A, 5);

        assertRead(1, 1);
    }

    @Test
    @DisplayName("Count confirmed when mistyped old code and fresh one confirmed")
    void should_countConfirmed_when_mistypedOldCodeAndFreshOneConfirmed() {
        code(A, "REGISTRATION", 40, true, 1, 1);
        confirmed(A, 5);

        assertRead(1, 1);
    }

    @Test
    @DisplayName("Leave out fresh code when only wrong codes typed")
    void should_leaveOutFreshCode_when_onlyWrongCodesTyped() {
        code(A, "REGISTRATION", 5, false, 2, 2);

        assertRead(0, 0);
    }

    @Test
    @DisplayName("Not count number when old code replaced by fresh one")
    void should_notCountNumber_when_oldCodeReplacedByFreshOne() {
        code(A, "REGISTRATION", 30, true, 0, 0);
        unanswered(A, 5);

        assertRead(0, 0);
    }

    @Test
    @DisplayName("Count number once when replacing code is old enough")
    void should_countNumberOnce_when_replacingCodeIsOldEnough() {
        code(A, "REGISTRATION", 30, true, 0, 0);
        unanswered(A, 21);

        assertRead(1, 0);
    }
}
