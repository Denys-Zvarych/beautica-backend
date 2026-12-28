package com.beautica.contract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WireMaskerTest {

    private static final String FIRST = "11111111-1111-1111-1111-111111111111";
    private static final String SECOND = "22222222-2222-2222-2222-222222222222";

    @Test
    @DisplayName("ids are numbered by first appearance")
    void should_numberIdsByFirstAppearance_when_sameIdRepeats() {
        String masked = WireMasker.mask(
                "{\"a\":\"" + SECOND + "\",\"b\":\"" + FIRST + "\",\"c\":\"/x/" + SECOND + "\"}", Map.of());

        assertThat(masked).isEqualTo("{\"a\":\"<uuid-1>\",\"b\":\"<uuid-2>\",\"c\":\"/x/<uuid-1>\"}");
    }

    @Test
    @DisplayName("a clock moment of another precision fails")
    void should_fail_when_clockMomentHasAnotherPrecision() {
        Map<String, Pattern> clock = Map.of("timestamp", WireMasker.ERROR_TIMESTAMP);

        assertThatThrownBy(() -> WireMasker.mask("{\"timestamp\":\"2035-03-05T08:00:00Z\"}", clock))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    @DisplayName("a malformed masked value fails")
    void should_fail_when_maskedValueIsMalformed() {
        assertThatThrownBy(() -> WireMasker.mask("{\"requestId\":\"abc\"}", Map.of()))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> WireMasker.mask("{\"accessToken\":\"a.b\"}", Map.of()))
                .isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> WireMasker.mask("{\"refreshToken\":\"short\"}", Map.of()))
                .isInstanceOf(AssertionError.class);
    }

    @Test
    @DisplayName("null and unknown fields stay untouched")
    void should_leaveNullAndUnknownFieldsUntouched_when_nothingNeedsMasking() {
        String body = "{\"accessToken\":null,\"createdAt\":\"2035-01-10T09:30:00Z\",\"price\":100.50}";

        assertThat(WireMasker.mask(body, Map.of())).isEqualTo(body);
    }

    @Test
    @DisplayName("every golden file on disk is named by a test")
    void should_nameEveryGoldenFile_when_sourcesAreScanned() throws IOException {
        String sources;
        try (Stream<Path> files = Files.list(Path.of("src/test/java/com/beautica/contract"))) {
            sources = files.map(WireMaskerTest::read).collect(Collectors.joining());
        }
        try (Stream<Path> goldens = Files.list(Path.of("src/test/resources/contract/boot-upgrade"))) {
            assertThat(goldens.map(file -> file.getFileName().toString().replaceFirst("\\.txt$", ""))
                    .filter(name -> !sources.contains('"' + name + '"')))
                    .as("golden files no test reads").isEmpty();
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
