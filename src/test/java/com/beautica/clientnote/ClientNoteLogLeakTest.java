package com.beautica.clientnote;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.auth.Role;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Phase 622 (D6, CLI-107, BOOK-45 parity) — the note text never reaches a log line. The whole real stack runs (filters,
 * controller, service, Hibernate, exception handler) with the server-side loggers raised to their most verbose level, a
 * Logback appender on the root collects every event (message, arguments, exception chain), and the unique marker text
 * must appear in none of them — on create, edit, read, list, and on the failure paths (stale version, invalid text,
 * undecryptable value). The test client's own loggers are excluded: they print the request the TEST sends.
 */
@Import(AbstractClientNoteIT.FakePrivateStorage.class)
@DisplayName("Client notes log hygiene — phase 622 (D6, CLI-107, BOOK-45 parity)")
class ClientNoteLogLeakTest extends AbstractClientNoteIT {

    private static final List<String> CLIENT_SIDE_LOGGERS = List.of(
            "org.springframework.web.client", "org.springframework.http.client", "org.springframework.http.converter",
            "org.springframework.boot.test", "org.apache.hc", "org.apache.http", "org.springframework.test");
    private static final Map<String, Level> SERVER_LOGGER_LEVELS = Map.of(
            "com.beautica", Level.TRACE,
            "org.hibernate.SQL", Level.DEBUG,
            "org.hibernate.orm.jdbc.bind", Level.TRACE,
            "org.springframework.web.servlet", Level.DEBUG,
            "org.springframework.security", Level.DEBUG,
            "org.springframework.transaction", Level.DEBUG);

    private final Map<String, Level> originalLevels = new LinkedHashMap<>();
    private ListAppender<ILoggingEvent> appender;
    private Logger root;

    @BeforeEach
    void startCapture() {
        root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        SERVER_LOGGER_LEVELS.forEach((name, level) -> {
            Logger logger = (Logger) LoggerFactory.getLogger(name);
            originalLevels.put(name, logger.getLevel());
            logger.setLevel(level);
        });
        appender = new ListAppender<>();
        appender.start();
        root.addAppender(appender);
    }

    @AfterEach
    void stopCapture() {
        root.detachAppender(appender);
        appender.stop();
        originalLevels.forEach((name, level) -> ((Logger) LoggerFactory.getLogger(name)).setLevel(level));
    }

    /** Every captured server-side event flattened to text: message, arguments and the exception chain. */
    private List<String> capturedLines() {
        List<String> lines = new ArrayList<>();
        for (ILoggingEvent event : new ArrayList<>(appender.list)) {
            if (CLIENT_SIDE_LOGGERS.stream().anyMatch(p -> event.getLoggerName().startsWith(p))) {
                continue;
            }
            StringBuilder line = new StringBuilder(event.getFormattedMessage());
            if (event.getArgumentArray() != null) {
                for (Object arg : event.getArgumentArray()) {
                    line.append(' ').append(arg);
                }
            }
            if (event.getThrowableProxy() != null) {
                line.append('\n').append(ThrowableProxyUtil.asString(event.getThrowableProxy()));
            }
            lines.add(event.getLoggerName() + " | " + line);
        }
        return lines;
    }

    private static String marker() {
        return "ЛОГМАРКЕР" + UUID.randomUUID().toString().replace("-", "");
    }

    @Test
    @DisplayName("create, edit, read, list: the note text appears in no log line of any server-side logger at TRACE")
    void should_logNoNoteText_when_createdEditedReadAndListed() {
        Master master = newMaster();
        UUID clientId = fixtures.seedUser(Role.CLIENT).userId();
        UUID bookingId = completedBooking(master, clientId, daysAgo(2));
        String created = marker();
        String edited = marker();

        ResponseEntity<String> create = seedNote(master.actor(), bookingId, created, 1);
        long version = data(create).path("version").asLong();
        ResponseEntity<String> edit = putText(master.actor(), bookingId, edited, version);
        noteCall(master.actor(), bookingId, HttpMethod.GET);
        listForUser(master.actor(), clientId);

        assertThat(create.getStatusCode()).as("create body=%s", create.getBody()).isEqualTo(HttpStatus.CREATED);
        assertThat(edit.getStatusCode()).as("edit body=%s", edit.getBody()).isEqualTo(HttpStatus.OK);
        List<String> lines = capturedLines();
        assertThat(lines).as("the capture saw server-side events at all").anyMatch(l -> l.contains("client-note"));
        assertThat(lines).noneMatch(l -> l.contains(created)).noneMatch(l -> l.contains(edited));
    }

    @Test
    @DisplayName("failure paths (stale version 409, control-char 400, empty 400, delete): no log line carries the submitted text")
    void should_logNoNoteText_when_writeIsRejected() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        String seed = marker();
        String stale = marker();
        String controlChar = marker();
        long version = data(putText(master.actor(), bookingId, seed)).path("version").asLong();

        ResponseEntity<String> staleWrite = putText(master.actor(), bookingId, stale, version + 7);
        ResponseEntity<String> invalid = putText(master.actor(), bookingId, controlChar + "\u0007", version);
        ResponseEntity<String> empty = putText(master.actor(), bookingId, "   ", version);
        noteCall(master.actor(), bookingId, HttpMethod.DELETE);

        assertThat(staleWrite.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(empty.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(capturedLines()).noneMatch(l -> l.contains(seed)).noneMatch(l -> l.contains(stale))
                .noneMatch(l -> l.contains(controlChar));
        assertThat(invalid.getBody()).as("the 400 body does not echo the text either").doesNotContain(controlChar);
    }

    @Test
    @DisplayName("an undecryptable stored value logs an error without the plaintext or the sealed value")
    void should_logNoTextOrSealedValue_when_openFails() {
        Master master = newMaster();
        UUID bookingId = completedBooking(master, fixtures.seedUser(Role.CLIENT).userId(), daysAgo(2));
        String text = marker();
        putText(master.actor(), bookingId, text);
        String sealed = jdbcTemplate.queryForObject("SELECT text_sealed FROM client_notes WHERE booking_id = ?",
                String.class, bookingId);
        String tampered = sealed.substring(0, sealed.length() - 6)
                + (sealed.charAt(sealed.length() - 6) == 'A' ? 'B' : 'A') + sealed.substring(sealed.length() - 5);
        jdbcTemplate.update("UPDATE client_notes SET text_sealed = ? WHERE booking_id = ?", tampered, bookingId);

        appender.list.clear(); // the write above legitimately TRACE-logs its bound (sealed) value; only the failing read is judged
        ResponseEntity<String> read = noteCall(master.actor(), bookingId, HttpMethod.GET);

        assertThat(read.getStatusCode().is5xxServerError()).isTrue();
        assertThat(capturedLines()).noneMatch(l -> l.contains(text)).noneMatch(l -> l.contains(sealed))
                .noneMatch(l -> l.contains(tampered));
    }
}
