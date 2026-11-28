package com.beautica.master.repository;

import com.beautica.AbstractIntegrationTest;
import com.beautica.master.entity.Master;
import com.beautica.master.entity.ScheduleExtraHours;
import com.beautica.master.entity.WeekdayMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * B561 — V272 schema guarantees and the repository's graph finders, against real Postgres: one row per
 * master+date, windows never cross midnight, the mode CHECK, defaults for raw inserts, cascade on master delete,
 * and the finders returning children without lazy loading.
 */
@DisplayName("schedule_extra_hours (V272) — constraints, defaults, cascade, graph finders (real Postgres)")
class ScheduleExtraHoursSchemaIT extends AbstractIntegrationTest {

    private static final LocalDate DATE = LocalDate.of(2027, 3, 10);

    @Autowired
    private ScheduleExtraHoursRepository repository;

    @Autowired
    private MasterRepository masterRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    private UUID seedMaster() {
        UUID userId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO users (id, email, password_hash, role, first_name, last_name, "
                        + "is_active, email_verified) VALUES (?, ?, 'x', 'INDEPENDENT_MASTER', 'Fn', 'Ln', true, true)",
                userId, "xh-schema-" + userId + "@beautica.test");
        UUID masterId = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO masters (id, user_id, master_type, review_count, is_active, "
                + "created_at, updated_at) VALUES (?, ?, 'INDEPENDENT_MASTER', 0, true, NOW(), NOW())",
                masterId, userId);
        return masterId;
    }

    private UUID insertRow(UUID masterId, LocalDate date, String mode) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update("INSERT INTO schedule_extra_hours (id, master_id, date, mode) VALUES (?, ?, ?, ?)",
                id, masterId, date, mode);
        return id;
    }

    @Test
    @DisplayName("should fill timestamps by default when raw insert omits them")
    void should_fillTimestampsByDefault_when_rawInsertOmitsThem() {
        UUID id = insertRow(seedMaster(), DATE, "INTERVAL");

        assertThat(jdbcTemplate.queryForObject(
                "SELECT created_at IS NOT NULL AND updated_at IS NOT NULL FROM schedule_extra_hours WHERE id = ?",
                Boolean.class, id)).isTrue();
    }

    @Test
    @DisplayName("should reject second row when same master and date")
    void should_rejectSecondRow_when_sameMasterAndDate() {
        UUID masterId = seedMaster();
        insertRow(masterId, DATE, "INTERVAL");

        assertThatThrownBy(() -> insertRow(masterId, DATE, "EXPLICIT_TIMES"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("should reject unknown mode")
    void should_rejectUnknownMode() {
        assertThatThrownBy(() -> insertRow(seedMaster(), DATE, "MIXED"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("should reject window when end is not after start")
    void should_rejectWindow_when_endIsNotAfterStart() {
        UUID extraId = insertRow(seedMaster(), DATE, "INTERVAL");

        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO schedule_extra_hours_intervals (extra_id, start_time, end_time) VALUES (?, '18:00', '09:00')",
                extraId)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO schedule_extra_hours_intervals (extra_id, start_time, end_time) VALUES (?, '18:00', '18:00')",
                extraId)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("should reject duplicate time when same slot twice")
    void should_rejectDuplicateTime_when_sameSlotTwice() {
        UUID extraId = insertRow(seedMaster(), DATE, "EXPLICIT_TIMES");
        jdbcTemplate.update("INSERT INTO schedule_extra_hours_times (extra_id, slot_time) VALUES (?, '10:00')", extraId);

        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO schedule_extra_hours_times (extra_id, slot_time) VALUES (?, '10:00')", extraId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    @DisplayName("should cascade children and parent when master is deleted")
    void should_cascadeChildrenAndParent_when_masterIsDeleted() {
        UUID masterId = seedMaster();
        UUID extraId = insertRow(masterId, DATE, "INTERVAL");
        jdbcTemplate.update(
                "INSERT INTO schedule_extra_hours_intervals (extra_id, start_time, end_time) VALUES (?, '18:00', '19:00')",
                extraId);

        jdbcTemplate.update("DELETE FROM masters WHERE id = ?", masterId);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM schedule_extra_hours WHERE id = ?", Long.class, extraId)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM schedule_extra_hours_intervals WHERE extra_id = ?", Long.class, extraId)).isZero();
    }

    @Test
    @DisplayName("should return children without lazy loading when finding by range")
    void should_returnChildrenWithoutLazyLoading_when_findingByRange() {
        UUID masterId = seedMaster();
        transactionTemplate.executeWithoutResult(status -> {
            Master master = masterRepository.getReferenceById(masterId);
            ScheduleExtraHours windows = ScheduleExtraHours.of(master, DATE, null);
            windows.changeMode(WeekdayMode.INTERVAL);
            windows.addInterval(LocalTime.of(18, 0), LocalTime.of(19, 30));
            repository.save(windows);
            ScheduleExtraHours times = ScheduleExtraHours.of(master, DATE.plusDays(1), null);
            times.changeMode(WeekdayMode.EXPLICIT_TIMES);
            times.addTime(LocalTime.of(10, 0));
            times.addTime(LocalTime.of(12, 0));
            repository.save(times);
        });

        // Outside any transaction: a lazy collection touched here would throw LazyInitializationException.
        List<ScheduleExtraHours> rows = repository.findByMasterIdAndDateBetween(masterId, DATE, DATE.plusDays(1));

        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).getIntervals()).hasSize(1);
        assertThat(rows.get(1).getTimes()).hasSize(2);
        assertThat(repository.findByMasterIdAndDate(masterId, DATE)).isPresent();
        assertThat(repository.findByMasterIdsAndDateBetween(List.of(masterId), DATE, DATE.plusDays(1))).hasSize(2);
        assertThat(repository.findByMasterIdAndDate(UUID.randomUUID(), DATE)).isEmpty();
    }
}
