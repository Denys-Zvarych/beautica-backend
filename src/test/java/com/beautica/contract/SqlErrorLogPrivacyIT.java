package com.beautica.contract;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.PatternLayout;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.AbstractIntegrationTest;
import com.beautica.common.observability.SentryEventCapture;
import io.sentry.SentryEvent;
import io.sentry.SentryOptions;
import io.sentry.JsonSerializer;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * Phase 703 — a real duplicate-key error through Hibernate, with the server's row detail ON (the test URL does not set
 * {@code logServerErrorDetail=false}, so this tests the second layer alone). Under the log levels of
 * {@code application-prod.yml} and the production line format, whichever logger writes the error, the duplicated value
 * appears neither in the output nor in what would reach Sentry.
 */
@DisplayName("Phase 703 — a duplicated value reaches neither the production log nor Sentry")
class SqlErrorLogPrivacyIT extends AbstractIntegrationTest {

    /** Not shaped like an e-mail, phone or token, so no redaction can hide a real leak. */
    private static final String VALUE = "DUPLICATEDVALUECANARY";
    private static final String PROBE_LOGGER = "com.beautica.PrivacyProbe";

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("should keep the duplicated value out of the log and Sentry when a unique key is violated")
    void should_keepValueOut_when_uniqueKeyViolated() throws Exception {
        Logger root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ListAppender<ILoggingEvent> captured = new ListAppender<>();
        captured.start();
        Map<Logger, Level> previous = new LinkedHashMap<>();
        jdbcTemplate.execute("CREATE TABLE privacy_probe (code text CONSTRAINT privacy_probe_code_uq UNIQUE)");
        try (SentryEventCapture sentry = SentryEventCapture.attach(root)) {
            jdbcTemplate.update("INSERT INTO privacy_probe (code) VALUES (?)", VALUE);
            applyProdLevels(previous);
            root.addAppender(captured);

            Throwable failure = catchThrowable(() -> new TransactionTemplate(transactionManager)
                    .executeWithoutResult(status -> entityManager
                            .createNativeQuery("INSERT INTO privacy_probe (code) VALUES (:code)")
                            .setParameter("code", VALUE)
                            .executeUpdate()));
            // What an unexpected handler does with such a failure: the event Sentry receives.
            LoggerFactory.getLogger(PROBE_LOGGER).error("duplicate key probe", failure);

            assertThat(failure).as("control: the server detail is on and the failure carries the value")
                    .isNotNull().hasStackTraceContaining(VALUE);
            assertThat(render(captured.list)).as("control: the appender captured and the prod format renders")
                    .contains("duplicate key probe");
            // The probe line itself carries the throwable on purpose; every OTHER line is the application's own.
            String output = render(captured.list.stream()
                    .filter(e -> !PROBE_LOGGER.equals(e.getLoggerName())).toList());
            assertThat(output).as("production log output").doesNotContain(VALUE);
            assertThat(sentry.forwarded()).as("control: Sentry received the error").isNotEmpty();
            for (SentryEvent event : sentry.forwarded()) {
                assertThat(json(event)).as("Sentry event").doesNotContain(VALUE);
            }
        } finally {
            root.detachAppender(captured);
            previous.forEach(Logger::setLevel);
            jdbcTemplate.execute("DROP TABLE privacy_probe");
        }
    }

    private static void applyProdLevels(Map<Logger, Level> previous) throws IOException {
        var prod = (EnumerablePropertySource<?>) new YamlPropertySourceLoader()
                .load("prod", new ClassPathResource("application-prod.yml")).get(0);
        String prefix = "logging.level.";
        for (String key : prod.getPropertyNames()) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            String name = key.substring(prefix.length());
            Logger logger = (Logger) LoggerFactory.getLogger(
                    "root".equals(name) ? org.slf4j.Logger.ROOT_LOGGER_NAME : name);
            previous.put(logger, logger.getLevel());
            logger.setLevel(Level.toLevel(String.valueOf(prod.getProperty(key))));
        }
        assertThat(previous).as("production log levels were read").isNotEmpty();
    }

    /** The real prod line format of {@code logback-spring.xml}, stack-trace member included. */
    private static String render(java.util.List<ILoggingEvent> events) throws Exception {
        String xml = Files.readString(Path.of("src/main/resources/logback-spring.xml"));
        String rules = Pattern.compile("<conversionRule[^>]*/>").matcher(xml).results()
                .map(result -> result.group()).collect(Collectors.joining());
        Matcher pattern = Pattern.compile("<springProfile name=\"prod\">.*?<pattern>(.*?)</pattern>", Pattern.DOTALL)
                .matcher(xml);
        assertThat(pattern.find()).as("prod pattern present").isTrue();
        LoggerContext context = new LoggerContext();
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(new ByteArrayInputStream(
                ("<configuration>" + rules + "</configuration>").getBytes(StandardCharsets.UTF_8)));
        PatternLayout layout = new PatternLayout();
        layout.setContext(context);
        layout.setPattern(pattern.group(1));
        layout.start();
        return events.stream().map(layout::doLayout).collect(Collectors.joining());
    }

    private static String json(SentryEvent event) throws IOException {
        StringWriter out = new StringWriter();
        new JsonSerializer(new SentryOptions()).serialize(event, out);
        return out.toString();
    }
}
