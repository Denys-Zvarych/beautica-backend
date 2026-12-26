package com.beautica.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.PreparedStatement;
import java.util.List;

/**
 * Test oracle for "sorted by Ukrainian name": sorts in the database under {@code COLLATE "uk-x-icu"}.
 * Java's code-point order and the cluster's default collation (musl in the test image) both put
 * І, Ї, Є and Ґ before А, so neither can be the expectation.
 */
public final class UkrainianOrder {

    private static final String SORT_SQL =
            "SELECT n FROM unnest(?) AS t(n) ORDER BY n COLLATE \"uk-x-icu\"";

    private UkrainianOrder() {
    }

    public static List<String> sorted(JdbcTemplate jdbcTemplate, List<String> names) {
        return jdbcTemplate.query(connection -> {
            PreparedStatement statement = connection.prepareStatement(SORT_SQL);
            statement.setArray(1, connection.createArrayOf("text", names.toArray()));
            return statement;
        }, (rs, rowNum) -> rs.getString(1));
    }
}
