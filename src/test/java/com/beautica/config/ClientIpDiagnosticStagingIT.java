package com.beautica.config;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.auth.filter.ClientIpDiagnosticFilter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = {
        "APP_RATE_LIMIT_DEBUG_CLIENT_IP=" + ClientIpDiagnosticStagingIT.CODE,
        "app.rate-limit.catalogue-browse-capacity=3"
})
class ClientIpDiagnosticStagingIT extends AbstractStagingProfileIT {

    static final String CODE = "itcode123456";
    private static final String PATH = "/api/v1/app/config";

    @Autowired
    private TestRestTemplate restTemplate;

    private final Logger logger = (Logger) LoggerFactory.getLogger(ClientIpDiagnosticFilter.class);
    private final CopyOnWriteArrayList<String> messages = new CopyOnWriteArrayList<>();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>() {
        @Override
        protected void append(ILoggingEvent event) {
            messages.add(event.getFormattedMessage());
        }
    };

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    private static String freshIp() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        return "198.51." + random.nextInt(256) + "." + (1 + random.nextInt(254));
    }

    private ResponseEntity<String> fetch(String query, String ip, String bearer) {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-Forwarded-For", ip);
        if (bearer != null) {
            headers.setBearerAuth(bearer);
        }
        return restTemplate.exchange(PATH + query, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    /** The line is written after the chain, so it can trail the response the client already has. */
    private List<String> lines(int count) {
        await().atMost(Duration.ofSeconds(10)).until(() -> messages.size() >= count);
        return List.copyOf(messages);
    }

    private static String field(String line, String name) {
        Matcher m = Pattern.compile(" " + name + "=(\\S+)").matcher(line);
        assertThat(m.find()).as("%s in %s", name, line).isTrue();
        return m.group(1);
    }

    @Test
    @DisplayName("three 200 lines then a 429 from the real bucket")
    void should_logThreeOksThenA429_when_bucketIsExhausted() {
        String ip = freshIp();

        List<Integer> statuses = java.util.stream.IntStream.rangeClosed(1, 4)
                .mapToObj(i -> fetch("?diag=" + CODE + "-t" + i, ip, null).getStatusCode().value())
                .toList();
        List<String> lines = lines(4).stream()
                .sorted(java.util.Comparator.comparingInt(l -> Integer.parseInt(field(l, "n"))))
                .toList();

        assertThat(statuses).containsExactly(200, 200, 200, 429);
        assertThat(lines).extracting(l -> field(l, "status")).containsExactly("200", "200", "200", "429");
        assertThat(lines).extracting(l -> field(l, "left")).containsExactly("2", "1", "0", "0");
        assertThat(lines).extracting(l -> field(l, "cap")).containsOnly("3");
        assertThat(lines.stream().map(l -> field(l, "used")).distinct()).hasSize(1);
    }

    @Test
    @DisplayName("the diag parameter changes neither body nor headers")
    void should_notChangeResponse_when_diagPresent() {
        String ip = freshIp();

        ResponseEntity<String> plain = fetch("", ip, null);
        ResponseEntity<String> tagged = fetch("?diag=" + CODE + "-same", ip, null);
        lines(1);

        assertThat(tagged.getStatusCode()).isEqualTo(plain.getStatusCode());
        assertThat(tagged.getBody()).isEqualTo(plain.getBody());
        assertThat(comparable(tagged.getHeaders())).isEqualTo(comparable(plain.getHeaders()));
    }

    private static HttpHeaders comparable(HttpHeaders source) {
        HttpHeaders copy = new HttpHeaders();
        copy.addAll(source);
        copy.remove("Date");
        copy.remove("X-Request-Id");
        return copy;
    }

    @Test
    @DisplayName("a junk bearer is logged as yes, token hidden")
    void should_showChargedBucketAndHideToken_when_junkBearer() {
        String ip = freshIp();

        ResponseEntity<String> response = fetch("?diag=" + CODE + "-junk", ip, "JUNKTOKENSECRET");
        String line = lines(1).get(0);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(field(line, "bearer")).isEqualTo("yes");
        assertThat(field(line, "left")).isEqualTo("2");
        assertThat(line).doesNotContain("JUNKTOKENSECRET").doesNotContain(CODE).doesNotContain(ip);
    }
}
