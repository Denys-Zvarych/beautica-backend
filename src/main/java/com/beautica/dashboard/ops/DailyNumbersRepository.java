package com.beautica.dashboard.ops;

import com.beautica.auth.phoneotp.PhoneOtpRepository;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Phase 795 (REL-45) — the counts of the morning mail. Counts, roles and times only: no row of a person leaves the
 * database. Review accounts ({@code users.is_review_account}) and bookings that involve one are left out, as in REL-28;
 * the booking rule is the one of {@code ReviewAccountWall}: the client, or the master's user, or the salon's owner.
 * A window is {@code (since, now]}. Every SQL text is a constant; all values are bound.
 */
@Repository
public class DailyNumbersRepository {

    private static final String REAL_USERS =
            "SELECT u.created_at AS at FROM users u WHERE NOT u.is_review_account";

    /** True for a booking {@code b} that involves no review account. */
    private static final String REAL_BOOKING = """
            NOT EXISTS (SELECT 1 FROM users cu WHERE cu.id = b.client_id AND cu.is_review_account)
               AND NOT EXISTS (SELECT 1 FROM masters rm
                                 LEFT JOIN users rmu ON rmu.id = rm.user_id
                                 LEFT JOIN salons rs ON rs.id = rm.salon_id
                                 LEFT JOIN users rso ON rso.id = rs.owner_id
                                WHERE rm.id = b.master_id
                                  AND (rmu.is_review_account OR rso.is_review_account))
            """;

    private static final String REAL_BOOKINGS =
            "SELECT b.created_at AS at, b.booking_source AS source FROM bookings b WHERE " + REAL_BOOKING;

    private static final String REAL_PUSH = """
            SELECT d.created_at AS at FROM device_tokens d
             WHERE NOT EXISTS (SELECT 1 FROM users u WHERE u.id = d.user_id AND u.is_review_account)
            """;

    private static final String USERS_BY_ROLE = """
            SELECT u.role AS key, count(*) AS n FROM users u
             WHERE NOT u.is_review_account AND u.created_at > :since AND u.created_at <= :now
             GROUP BY u.role ORDER BY u.role
            """;

    private static final String BOOKINGS_BY_SOURCE = "SELECT r.source AS key, count(*) AS n FROM (" + REAL_BOOKINGS
            + ") r WHERE r.at > :since AND r.at <= :now GROUP BY r.source ORDER BY r.source";

    private static final String PUSH_COUNT =
            "SELECT count(*) FROM (" + REAL_PUSH + ") r WHERE r.at > :since AND r.at <= :now";

    /** 788 D3 ({@link PhoneOtpRepository#CODE_READINGS}) per number, without review accounts' numbers. */
    private static final String CODE_NUMBERS = "SELECT count(*) AS numbers, "
            + "count(*) FILTER (WHERE n.confirmed) AS confirmed FROM ("
            + "SELECT bool_or(r.confirmed) AS confirmed FROM (" + PhoneOtpRepository.CODE_READINGS + ") r "
            + "WHERE NOT EXISTS (SELECT 1 FROM users u WHERE u.phone_number = r.phone AND u.is_review_account) "
            + "GROUP BY r.phone) n";

    /**
     * Messages given up, without those about a review account or a booking that involves one. {@code aggregate_id} is
     * a booking id (booking events), a user id ({@code REQUEST_DECIDED}) or a feed row id ({@code INAPP_PUSH}); ids are
     * UUIDs, so each test below matches its own kind only. A message without such an id stays counted.
     */
    private static final String DEAD_MESSAGES = "SELECT count(*) FROM notification_outbox o "
            + "WHERE o.status = 'DEAD' AND o.updated_at > :since AND o.updated_at <= :now "
            + "AND NOT EXISTS (SELECT 1 FROM bookings b WHERE b.id = o.aggregate_id AND NOT (" + REAL_BOOKING + ")) "
            + "AND NOT EXISTS (SELECT 1 FROM users u WHERE u.id = o.aggregate_id AND u.is_review_account) "
            + "AND NOT EXISTS (SELECT 1 FROM in_app_notification n WHERE n.id = o.aggregate_id "
            + "AND (EXISTS (SELECT 1 FROM users ru WHERE ru.id = n.recipient_user_id AND ru.is_review_account) "
            + "OR EXISTS (SELECT 1 FROM bookings b WHERE (b.id = n.booking_id "
            + "OR b.appointment_id = n.appointment_id) AND NOT (" + REAL_BOOKING + "))))";

    /** How often something succeeded since {@code :since}, the second longest pause between two, and the last one. */
    private static final String ACTIVITY = """
            WITH recent AS (SELECT a.at FROM (%1$s) a WHERE a.at > :since AND a.at <= :now),
                 pauses AS (SELECT at - lag(at) OVER (ORDER BY at) AS pause FROM recent)
            SELECT (SELECT count(*) FROM recent) AS successes,
                   (SELECT CAST(EXTRACT(EPOCH FROM pause) AS bigint) FROM pauses
                     WHERE pause IS NOT NULL ORDER BY pause DESC OFFSET 1 LIMIT 1) AS second_pause,
                   (SELECT max(l.at) FROM (%1$s) l WHERE l.at <= :now) AS last_at
            """;

    private static final String USER_ACTIVITY = ACTIVITY.formatted(REAL_USERS);
    private static final String PUSH_ACTIVITY = ACTIVITY.formatted(REAL_PUSH);
    private static final String BOOKING_ACTIVITY = ACTIVITY.formatted(
            "SELECT r.at FROM (" + REAL_BOOKINGS + ") r WHERE r.source = :source");

    private final NamedParameterJdbcTemplate jdbc;

    public DailyNumbersRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Map<String, Long> newUsersByRole(Instant since, Instant now) {
        return countsByKey(USERS_BY_ROLE, window(since, now));
    }

    /** By {@code booking_source}: APP, LINK, STAFF. */
    public Map<String, Long> newBookingsBySource(Instant since, Instant now) {
        return countsByKey(BOOKINGS_BY_SOURCE, window(since, now));
    }

    public long newPushPhones(Instant since, Instant now) {
        return jdbc.queryForObject(PUSH_COUNT, window(since, now), Long.class);
    }

    public CodeNumbers codeNumbers(Instant since, Instant until) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("since", utc(since))
                .addValue("until", utc(until));
        return jdbc.queryForObject(CODE_NUMBERS, params,
                (row, index) -> new CodeNumbers(row.getLong("numbers"), row.getLong("confirmed")));
    }

    public long givenUpMessages(Instant since, Instant now) {
        return jdbc.queryForObject(DEAD_MESSAGES, window(since, now), Long.class);
    }

    public Activity userActivity(Instant since, Instant now) {
        return activity(USER_ACTIVITY, window(since, now));
    }

    public Activity bookingActivity(String source, Instant since, Instant now) {
        return activity(BOOKING_ACTIVITY, window(since, now).addValue("source", source));
    }

    public Activity pushActivity(Instant since, Instant now) {
        return activity(PUSH_ACTIVITY, window(since, now));
    }

    private Activity activity(String sql, MapSqlParameterSource params) {
        return jdbc.queryForObject(sql, params, DailyNumbersRepository::activityOf);
    }

    private Map<String, Long> countsByKey(String sql, MapSqlParameterSource params) {
        Map<String, Long> counts = new LinkedHashMap<>();
        jdbc.query(sql, params, row -> {
            counts.put(row.getString("key"), row.getLong("n"));
        });
        return counts;
    }

    private static Activity activityOf(ResultSet row, int index) throws SQLException {
        long successes = row.getLong("successes");
        long pause = row.getLong("second_pause");
        Duration secondPause = row.wasNull() ? null : Duration.ofSeconds(pause);
        OffsetDateTime last = row.getObject("last_at", OffsetDateTime.class);
        return new Activity(successes, secondPause, last == null ? null : last.toInstant());
    }

    private static MapSqlParameterSource window(Instant since, Instant now) {
        return new MapSqlParameterSource().addValue("since", utc(since)).addValue("now", utc(now));
    }

    private static OffsetDateTime utc(Instant at) {
        return OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
    }

    /**
     * @param successes   how many in the silence window
     * @param secondPause the second longest pause between two of them, {@code null} below three
     * @param lastAt      the last one ever, {@code null} when never
     */
    public record Activity(long successes, Duration secondPause, Instant lastAt) {
    }

    /** Different numbers that got an SMS code, and how many of them confirmed one. */
    public record CodeNumbers(long numbers, long confirmed) {
    }
}
