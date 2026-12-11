package com.beautica.config;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertyName;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.io.ClassPathResource;

import java.util.HashMap;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/** Loads the MAIN application.yml (no test profile, no Spring context) so a mis-nested block cannot hide behind application-test.yml. */
class MainApplicationYmlBindingTest {

    private static Binder binder;

    @BeforeAll
    static void load() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        Properties props = yaml.getObject();
        Map<String, Object> map = new HashMap<>();
        props.forEach((k, v) -> map.put(k.toString(), v));
        binder = new Binder(new MapConfigurationPropertySource(map));
    }

    @Test
    void should_keepInappRetentionAndCleanup_when_mainYmlLoaded() {
        assertThat(binder.bind("notification.inapp.retention-days", Integer.class).orElse(null)).isEqualTo(90);
        assertThat(binder.bind("notification.inapp.cleanup.enabled", Boolean.class).orElse(null)).isTrue();
        assertThat(binder.bind(ConfigurationPropertyName.of("notification.inapp.cleanup.cron"), org.springframework.boot.context.properties.bind.Bindable.of(String.class)).isBound()).isTrue();
    }

    @Test
    void should_resolvePrivateBlobPurgeRetryKeys_when_mainYmlLoaded() {
        assertThat(binder.bind("app.private-blob-purge.retry.fixed-delay-ms", Long.class).orElse(null)).isEqualTo(300000L);
        assertThat(binder.bind("app.private-blob-purge.retry.initial-delay-ms", Long.class).orElse(null)).isEqualTo(60000L);
        assertThat(binder.bind("notification.private-blob-purge.retry.fixed-delay-ms", Long.class).isBound()).isFalse();
    }
}
