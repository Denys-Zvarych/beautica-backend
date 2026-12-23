package com.beautica.migration;

import com.beautica.TestPostgresImage;
import com.beautica.user.email.EmailNormaliser;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.PostgreSQLContainer;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** B689 (D2) — V283–V286 on private containers: migrate to V282, seed, migrate the rest. */
@DisplayName("V283–V286 — lower-case users.email, email_source, step-up lockout notice type")
class V283MigrationIT {

    private static PostgreSQLContainer<?> postgres;
    private static JdbcTemplate jdbc;
    private static final UUID MIXED = UUID.randomUUID();

    @BeforeAll
    static void migrateWithSeed() {
        postgres = new PostgreSQLContainer<>(TestPostgresImage.IMAGE);
        postgres.start();
        DataSource dataSource = dataSource(postgres);
        jdbc = new JdbcTemplate(dataSource);
        flyway(dataSource, "282").migrate();
        insert(jdbc, MIXED, "A@x.example");
        insert(jdbc, UUID.randomUUID(), "b@x.example");
        insert(jdbc, UUID.randomUUID(), null);
        insert(jdbc, UUID.randomUUID(), null);
        flyway(dataSource, "286").migrate();
    }

    @AfterAll
    static void stop() {
        if (postgres != null) {
            postgres.stop();
        }
    }

    private static DataSource dataSource(PostgreSQLContainer<?> container) {
        return new DriverManagerDataSource(container.getJdbcUrl(), container.getUsername(), container.getPassword());
    }

    private static Flyway flyway(DataSource dataSource, String target) {
        return Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target(target).load();
    }

    private static void insert(JdbcTemplate target, UUID id, String email) {
        target.update("INSERT INTO users (id, email, password_hash, role, phone_number, phone_verified_at, is_active, "
                        + "created_at, updated_at) VALUES (?, ?, 'x', 'CLIENT', ?, now(), true, now(), now())",
                id, email, "+38067" + String.format("%07d", Math.abs(id.hashCode() % 10_000_000)));
    }

    @Test
    @DisplayName("existing emails are lower-cased and NULLs are left alone")
    void should_lowerCaseEmails_andLeaveNullsAlone() {
        assertThat(jdbc.queryForObject("SELECT email FROM users WHERE id = ?", String.class, MIXED))
                .isEqualTo("a@x.example");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE email IS NULL", Integer.class)).isEqualTo(2);
    }

    @Test
    @DisplayName("the lockout notice type is admitted and its CHECKs are validated")
    void should_admitAndValidateTheLockoutNotice() {
        int inserted = jdbc.update("INSERT INTO in_app_notification (id, recipient_user_id, type, dedup_key) "
                        + "VALUES (?, ?, 'SECURITY_STEP_UP_LOCKOUT', ?)",
                UUID.randomUUID(), MIXED, "SECURITY_STEP_UP_LOCKOUT:" + MIXED + ":1763202600");

        assertThat(inserted).isOne();
        assertThat(jdbc.queryForList("SELECT convalidated FROM pg_constraint WHERE conname IN "
                + "('in_app_notification_type_chk','in_app_notification_shape_chk',"
                + "'in_app_notification_dedup_key_chk','in_app_notification_masked_contact_chk')", Boolean.class))
                .containsExactly(true, true, true, true);
    }

    @ParameterizedTest
    @DisplayName("an invalid email state is rejected by its constraint")
    @ValueSource(strings = {
            "UPDATE users SET email = 'A@x.example' WHERE email = 'a@x.example'|users_email_lower_ascii",
            "UPDATE users SET manual_email = 'm@x.example' WHERE email = 'a@x.example'|users_manual_email_needs_source",
            "UPDATE users SET email_source = 'FOO', email_verified = true WHERE email = 'a@x.example'|users_email_source_check",
            "UPDATE users SET email_source = 'GOOGLE', email_verified = false WHERE email = 'a@x.example'|users_managed_email_confirmed",
            "UPDATE users SET email_source = 'GOOGLE', email_verified = true WHERE email IS NULL|users_managed_email_confirmed"})
    void should_rejectInvalidEmailState(String statementAndConstraint) {
        String[] parts = statementAndConstraint.split("\\|");

        assertThatThrownBy(() -> jdbc.update(parts[0]))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(parts[1]);
    }

    @ParameterizedTest
    @DisplayName("a Java-normalised non-ASCII address is accepted")
    @ValueSource(strings = {"İSA@example.com", "ẞTRASSE@example.com"})
    void should_acceptJavaNormalisedNonAsciiAddress(String raw) {
        insert(jdbc, UUID.randomUUID(), EmailNormaliser.normalise(raw));
    }

    @Test
    @DisplayName("case-variant duplicates fail the migration and change nothing")
    void should_failLoudlyAndChangeNothing_when_caseVariantDuplicates() {
        try (PostgreSQLContainer<?> other = new PostgreSQLContainer<>(TestPostgresImage.IMAGE)) {
            other.start();
            DataSource dataSource = dataSource(other);
            JdbcTemplate otherJdbc = new JdbcTemplate(dataSource);
            flyway(dataSource, "282").migrate();
            insert(otherJdbc, UUID.randomUUID(), "C@x.example");
            insert(otherJdbc, UUID.randomUUID(), "c@x.example");

            assertThatThrownBy(() -> flyway(dataSource, "286").migrate())
                    .isInstanceOf(FlywayException.class)
                    .hasMessageContaining("V283: case-variant duplicate emails");
            assertThat(otherJdbc.queryForList("SELECT email FROM users ORDER BY email", String.class))
                    .containsExactlyInAnyOrder("C@x.example", "c@x.example");
        }
    }
}
