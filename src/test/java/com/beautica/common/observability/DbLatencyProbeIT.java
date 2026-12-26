package com.beautica.common.observability;

import com.beautica.AbstractIntegrationTest;
import com.beautica.common.observability.DbLatencyProbe.CheckpointCounters;
import com.beautica.common.observability.DbLatencyProbe.ProbeSample;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.sql.Timestamp;
import java.util.Optional;
import java.util.OptionalLong;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("DbLatencyProbe — write probe + pg_stat_checkpointer on real PostgreSQL (REL-30)")
class DbLatencyProbeIT extends AbstractIntegrationTest {

    @Autowired
    private DbLatencyProbe probe;

    @Test
    void should_updateRowAndReturnTimings_when_writeProbeRuns() {
        Timestamp before = jdbcTemplate.queryForObject("SELECT probed_at FROM db_health_probe WHERE id = 1",
                Timestamp.class);

        ProbeSample sample = probe.writeProbe();

        Timestamp after = jdbcTemplate.queryForObject("SELECT probed_at FROM db_health_probe WHERE id = 1",
                Timestamp.class);
        assertThat(sample.failed()).isFalse();
        assertThat(sample.acquireMs()).isNotNegative();
        assertThat(sample.execMs()).isNotNegative();
        assertThat(sample.commitMs()).isNotNegative();
        assertThat(after).isAfter(before);
    }

    @Test
    void should_readCheckpointer_when_appRoleQueriesStatsView() {
        Optional<CheckpointCounters> counters = probe.readCheckpointer();

        assertThat(counters).isPresent();
        assertThat(counters.get().numDone()).isNotNegative();
    }

    @Test
    void should_growNumDone_when_checkpointRuns() {
        // CHECKPOINT needs superuser (or pg_checkpoint); the Testcontainers role is the bootstrap superuser. Fail loudly
        // instead of skipping so a changed test DB role cannot silently disable this check.
        Boolean superuser = jdbcTemplate.queryForObject(
                "SELECT rolsuper FROM pg_roles WHERE rolname = current_user", Boolean.class);
        assertThat(superuser).as("test DB role must be a superuser to run CHECKPOINT").isTrue();
        long before = probe.readCheckpointer().orElseThrow().numDone();

        jdbcTemplate.execute("CHECKPOINT");

        long after = probe.readCheckpointer().orElseThrow().numDone();
        assertThat(after).isGreaterThan(before);
    }

    @Test
    void should_returnPositiveSize_when_databaseSizeRead() {
        OptionalLong size = probe.readDatabaseSizeBytes();

        assertThat(size).isPresent();
        assertThat(size.getAsLong()).isPositive();
    }
}
