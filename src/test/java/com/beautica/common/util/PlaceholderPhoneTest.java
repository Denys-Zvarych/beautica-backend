package com.beautica.common.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class PlaceholderPhoneTest {

    @ParameterizedTest
    @ValueSource(strings = {"+380999999999", "+380666666666", "+380671234567", "+380500000000", "+380637654321",
            "+380990123456"})
    void should_flagPlaceholder_when_localPartRepeatedOrSequential(String phone) {
        boolean result = PlaceholderPhone.isPlaceholder(phone);

        assertThat(result).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"+380671234568", "+380501112233", "+380979999998", "+380631234576", "+380991111112",
            "+48123456789"})
    @NullAndEmptySource
    void should_notFlag_when_realOrMalformedPhone(String phone) {
        boolean result = PlaceholderPhone.isPlaceholder(phone);

        assertThat(result).isFalse();
    }

    @Test
    void should_buildPredicateForColumn_when_sqlPredicateCalled() {
        String predicate = PlaceholderPhone.sqlPredicate("b.guest_phone");

        assertThat(predicate).isEqualTo(PlaceholderPhone.SQL_B_GUEST_PHONE)
                .contains("substr(b.guest_phone, 7) IN ('0123456'")
                .contains("{6}$' OR");
    }
}
