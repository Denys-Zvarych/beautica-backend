package com.beautica.common.util;

import com.beautica.AbstractIntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CLI-135 parity: the SQL predicate must flag exactly what {@link PlaceholderPhone#isPlaceholder(String)} flags,
 * including NULL (false, never NULL) and every non-E.164 shape.
 */
class PlaceholderPhonePredicateParityIT extends AbstractIntegrationTest {

    private static final List<String> INPUTS = Arrays.asList(
            "+380501234567", "+380501111111", "+380500000000", "+380509876543", "+380500123456",
            "+380506543210", "+380502345678", "+380503456789", "+380507654321", "+380508765432",
            "+380509999999", "+380501234568", "+380671234501", "+380931112223", "+380504567890",
            null,
            "380501234567", "380501111111",
            "0501234567", "0501111111",
            "+38050123456789", "+38050111111111", "+3805012345678",
            "+380441234567", "+380441111111", "+380440000000",
            "", "abc", "+380501234567 ");

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void should_agreeWithJavaIsPlaceholder_when_sqlPredicateEvaluatedOverSameInputs() {
        String predicate = PlaceholderPhone.sqlPredicate("v.phone");
        List<String> failures = new ArrayList<>();

        for (String input : INPUTS) {
            Boolean sql = jdbc.queryForObject(
                    "SELECT " + predicate + " FROM (VALUES (CAST(? AS text))) AS v(phone)", Boolean.class, input);

            if (sql == null || sql != PlaceholderPhone.isPlaceholder(input)) {
                failures.add(input + " -> sql=" + sql);
            }
        }

        assertThat(failures).isEmpty();
    }

    @Test
    void should_flagPlaceholderAndNotRealNumbers_when_sqlPredicateEvaluated() {
        String predicate = PlaceholderPhone.sqlPredicate("v.phone");

        Boolean placeholder = jdbc.queryForObject(
                "SELECT " + predicate + " FROM (VALUES ('+380501234567')) AS v(phone)", Boolean.class);
        Boolean real = jdbc.queryForObject(
                "SELECT " + predicate + " FROM (VALUES ('+380671234501')) AS v(phone)", Boolean.class);
        Boolean nullPhone = jdbc.queryForObject(
                "SELECT " + predicate + " FROM (VALUES (CAST(NULL AS text))) AS v(phone)", Boolean.class);

        assertThat(placeholder).isTrue();
        assertThat(real).isFalse();
        assertThat(nullPhone).isFalse();
    }
}
