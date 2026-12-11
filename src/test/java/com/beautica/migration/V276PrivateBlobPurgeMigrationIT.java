package com.beautica.migration;

import com.beautica.AbstractIntegrationTest;
import com.beautica.media.repository.PrivateBlobPurgeRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Phase 627 (MED-71, D16) — V276 contract: the {@code private_blob_purge} table, its PK / index / CHECKs, and the
 * "duplicate enqueue is a no-op + 5-minute grace" behaviour, asserted on the real catalog and real rows.
 */
@DisplayName("V276 migration — private_blob_purge retry queue")
class V276PrivateBlobPurgeMigrationIT extends AbstractIntegrationTest {

    private static final String CHECK_NAME = "chk_private_blob_purge_key_format";
    private static final String INSERT = "INSERT INTO private_blob_purge (key, next_attempt_at) VALUES (?, now())";

    @Autowired private PrivateBlobPurgeRepository repository;

    private static String validKey(String ext) {
        return "client-notes/" + UUID.randomUUID() + "/" + UUID.randomUUID() + "." + ext;
    }

    @Test
    @DisplayName("Flyway recorded V276 as a successful migration")
    void should_haveAppliedV276_when_flywayHistoryRead() {
        Boolean success = jdbcTemplate.queryForObject(
                "SELECT success FROM flyway_schema_history WHERE version = '276'", Boolean.class);

        assertThat(success).isTrue();
    }

    @Test
    @DisplayName("columns have the documented types, lengths and nullability")
    void should_haveDocumentedColumns() {
        List<Map<String, Object>> columns = jdbcTemplate.queryForList("""
                SELECT column_name, data_type, is_nullable, character_maximum_length, column_default
                FROM information_schema.columns WHERE table_name = 'private_blob_purge' ORDER BY column_name""");

        assertThat(columns).extracting(c -> c.get("column_name"), c -> c.get("data_type"), c -> c.get("is_nullable"),
                        c -> c.get("character_maximum_length"))
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("attempts", "integer", "NO", null),
                        org.assertj.core.groups.Tuple.tuple("enqueued_at", "timestamp with time zone", "NO", null),
                        org.assertj.core.groups.Tuple.tuple("key", "character varying", "NO", 1024),
                        org.assertj.core.groups.Tuple.tuple("last_error", "character varying", "YES", 200),
                        org.assertj.core.groups.Tuple.tuple("next_attempt_at", "timestamp with time zone", "NO", null));
    }

    @Test
    @DisplayName("primary key is exactly (key)")
    void should_haveKeyAsPrimaryKey() {
        List<String> pk = jdbcTemplate.queryForList("""
                SELECT kcu.column_name FROM information_schema.table_constraints tc
                JOIN information_schema.key_column_usage kcu ON kcu.constraint_name = tc.constraint_name
                WHERE tc.table_name = 'private_blob_purge' AND tc.constraint_type = 'PRIMARY KEY'""", String.class);

        assertThat(pk).containsExactly("key");
    }

    @Test
    @DisplayName("index idx_private_blob_purge_next_attempt exists on next_attempt_at")
    void should_haveNextAttemptIndex() {
        String def = jdbcTemplate.queryForObject("SELECT indexdef FROM pg_indexes "
                + "WHERE tablename = 'private_blob_purge' AND indexname = 'idx_private_blob_purge_next_attempt'",
                String.class);

        assertThat(def).contains("(next_attempt_at)");
    }

    @Test
    @DisplayName("attempts defaults to 0 and a negative value violates the CHECK")
    void should_defaultAttemptsToZero_and_rejectNegative() {
        String key = validKey("jpg");
        jdbcTemplate.update(INSERT, key);

        assertThat(jdbcTemplate.queryForObject("SELECT attempts FROM private_blob_purge WHERE key = ?", Integer.class,
                key)).isZero();
        assertThatThrownBy(() -> jdbcTemplate.update(
                "INSERT INTO private_blob_purge (key, attempts, next_attempt_at) VALUES (?, -1, now())", validKey("png")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest(name = "rejects {0}")
    @ValueSource(strings = {
            "client-notes/../x.jpg",
            "/x",
            "client-notes/00000000-0000-0000-0000-000000000001/../../etc.jpg",
            "other-prefix/00000000-0000-0000-0000-000000000001/00000000-0000-0000-0000-000000000002.jpg",
            "client-notes/00000000-0000-0000-0000-000000000001/00000000-0000-0000-0000-000000000002.gif",
            "client-notes/ABCDEF/00000000-0000-0000-0000-000000000002.jpg"})
    @DisplayName("key CHECK rejects traversal, absolute, foreign-prefix, unknown-extension and uppercase keys")
    void should_rejectMalformedKey(String key) {
        assertThatThrownBy(() -> jdbcTemplate.update(INSERT, key))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining(CHECK_NAME);
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM private_blob_purge", Integer.class)).isZero();
    }

    @ParameterizedTest(name = "accepts .{0}")
    @ValueSource(strings = {"jpg", "png", "webp"})
    @DisplayName("key CHECK accepts a well-formed key for each allowed extension")
    void should_acceptWellFormedKey(String ext) {
        String key = validKey(ext);

        jdbcTemplate.update(INSERT, key);

        assertThat(jdbcTemplate.queryForList("SELECT key FROM private_blob_purge", String.class)).containsExactly(key);
    }

    @Test
    @DisplayName("enqueueing the same key twice keeps one row, and a fresh row waits about 5 minutes (grace)")
    void should_beNoOp_when_sameKeyEnqueuedTwice_and_applyGrace() {
        String key = validKey("jpg");

        repository.enqueue(List.of(key));
        repository.enqueue(List.of(key));

        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM private_blob_purge", Integer.class)).isEqualTo(1);
        Double secs = jdbcTemplate.queryForObject("SELECT extract(epoch FROM next_attempt_at - now()) "
                + "FROM private_blob_purge WHERE key = ?", Double.class, key);
        assertThat(secs).as("grace = 5 min").isBetween(240.0, 300.0);
    }
}
