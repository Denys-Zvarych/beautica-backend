package com.beautica.config;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 709 — Boot ignores a renamed or unknown setting without a word ({@code server.error.*} became
 * {@code spring.web.error.*}). Every {@code spring.}, {@code server.} and {@code management.} key of our yml files
 * must be one the jars on the classpath still declare in their configuration metadata.
 */
@DisplayName("Phase 709 — no setting of ours is one Spring Boot would silently ignore")
class ConfigKeysRecognisedTest {

    private static final List<String> FILES = List.of("application.yml", "application-prod.yml",
            "application-staging.yml", "application-local.yml", "application-test.yml");

    private static final List<String> CHECKED_PREFIXES = List.of("spring.", "server.", "management.");

    private final Set<String> known = new HashSet<>();
    private final Set<String> maps = new HashSet<>();

    @Test
    @DisplayName("should declare every spring, server and management key in the classpath metadata")
    void should_recogniseEveryKey_when_ymlFilesAreRead() throws IOException {
        readMetadata();
        assertThat(known).as("control: metadata was read, a removed key is not counted as known")
                .contains(canonical("spring.web.error.include-message"),
                        canonical("spring.http.converters.preferred-json-mapper"))
                .doesNotContain(canonical("server.error.include-message"));

        List<String> ignored = new ArrayList<>();
        int checked = 0;
        for (String file : FILES) {
            for (PropertySource<?> document : new YamlPropertySourceLoader().load(file, new ClassPathResource(file))) {
                for (String key : ((EnumerablePropertySource<?>) document).getPropertyNames()) {
                    if (CHECKED_PREFIXES.stream().noneMatch(key::startsWith)) {
                        continue;
                    }
                    checked++;
                    if (!isKnown(canonical(key))) {
                        ignored.add(file + ": " + key);
                    }
                }
            }
        }

        assertThat(checked).as("control: our keys were read").isGreaterThan(30);
        assertThat(ignored).as("settings Spring Boot no longer reads").isEmpty();
    }

    private void readMetadata() throws IOException {
        ObjectMapper mapper = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
        for (URL url : Collections.list(getClass().getClassLoader()
                .getResources("META-INF/spring-configuration-metadata.json"))) {
            try (InputStream in = url.openStream()) {
                for (JsonNode property : mapper.readTree(in).path("properties")) {
                    // Level "error" is how the metadata marks a key that is no longer bound.
                    if ("error".equals(property.path("deprecation").path("level").asText())) {
                        continue;
                    }
                    String name = canonical(property.path("name").asText());
                    known.add(name);
                    String type = property.path("type").asText();
                    if (type.startsWith("java.util.Map") || type.equals("java.util.Properties")) {
                        maps.add(name);
                    }
                }
            }
        }
    }

    private boolean isKnown(String key) {
        return known.contains(key) || maps.stream().anyMatch(map -> key.startsWith(map + "."));
    }

    private static String canonical(String key) {
        return key.replaceAll("\\[[^\\]]*]", "").replace("-", "").replace("_", "").toLowerCase(java.util.Locale.ROOT);
    }
}
