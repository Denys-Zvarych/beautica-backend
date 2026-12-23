package com.beautica.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProdLoggingConfigTest {

    @Test
    @DisplayName("application-prod.yml silences SqlExceptionHelper: its message carries row values such as an email")
    void should_silenceSqlExceptionHelper_when_prodProfile() throws IOException {
        List<PropertySource<?>> prod = new YamlPropertySourceLoader()
                .load("prod", new ClassPathResource("application-prod.yml"));

        Object level = prod.get(0).getProperty("logging.level.org.hibernate.engine.jdbc.spi.SqlExceptionHelper");

        assertThat(String.valueOf(level)).isEqualTo("OFF");
    }
}
