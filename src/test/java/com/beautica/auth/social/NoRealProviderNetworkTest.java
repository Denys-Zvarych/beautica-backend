package com.beautica.auth.social;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B671 grep gate (R-BQ29) — no test may point a provider property at a real Google/Apple host. Test resources never
 * mention them; a Java test line that sets a {@code jwks-url} / {@code app.auth.social.*} property to one of those
 * hosts must be a WireMock-backed value instead.
 */
@DisplayName("No test property points social sign-in at a real provider host (B671)")
class NoRealProviderNetworkTest {

    private static final List<String> REAL_HOSTS = List.of("googleapis.com", "appleid.apple.com");

    @Test
    @DisplayName("test resources contain no real provider host")
    void should_findNoRealHost_inTestResources() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/test/resources"))) {
            List<String> offenders = files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().matches(".*\\.(ya?ml|properties)$"))
                    .filter(p -> containsRealHost(read(p)))
                    .map(Path::toString).toList();

            assertThat(offenders).isEmpty();
        }
    }

    @Test
    @DisplayName("no Java test sets a social/JWKS property to a real provider host")
    void should_findNoRealHost_inTestPropertyLines() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("src/test/java"))) {
            List<String> offenders = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.getFileName().toString().equals("NoRealProviderNetworkTest.java"))
                    .flatMap(p -> read(p).lines()
                            .filter(l -> l.contains("app.auth.social") || l.toLowerCase().contains("jwks-url")
                                    || l.contains("setJwksUrl"))
                            .filter(NoRealProviderNetworkTest::containsRealHost)
                            .map(l -> p + ": " + l.strip()))
                    .toList();

            assertThat(offenders).isEmpty();
        }
    }

    private static boolean containsRealHost(String text) {
        return REAL_HOSTS.stream().anyMatch(text::contains);
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
