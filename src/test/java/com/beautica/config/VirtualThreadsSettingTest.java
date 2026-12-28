package com.beautica.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 753 — no {@code application*.yml}, main or test, may switch virtual threads on (Java 21 carrier pinning). */
@DisplayName("Virtual threads stay off in every application*.yml (phase 753)")
class VirtualThreadsSettingTest {

    private static final String PROPERTY = "spring.threads.virtual.enabled";
    private static final Path MAIN = Path.of("src/main/resources");
    private static final Path TEST = Path.of("src/test/resources");

    @Test
    @DisplayName("application.yml says false and every other application*.yml that sets it says exactly false")
    void should_keepVirtualThreadsOff_inEveryApplicationYml() {
        List<Path> files = new ArrayList<>(applicationYmls(MAIN));
        files.addAll(applicationYmls(TEST));

        assertThat(files).contains(MAIN.resolve("application.yml"), TEST.resolve("application-test.yml"));
        assertThat(values(MAIN.resolve("application.yml"))).containsExactly("false");
        for (Path file : files) {
            assertThat(values(file)).as(file.toString()).allMatch("false"::equals);
        }
    }

    private static List<Path> applicationYmls(Path directory) {
        try (Stream<Path> paths = Files.list(directory)) {
            return paths.filter(p -> p.getFileName().toString().matches("application.*\\.ya?ml")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The property's value in every YAML document of the file that sets it. */
    private static List<String> values(Path file) {
        try {
            return new YamlPropertySourceLoader().load(file.toString(), new FileSystemResource(file)).stream()
                    .filter(source -> source.containsProperty(PROPERTY))
                    .map(source -> String.valueOf(source.getProperty(PROPERTY)))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
