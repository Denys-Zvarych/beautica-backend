package com.beautica.auth.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.config.ClientIpProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ClientIpResolver — the one per-IP rule shared by the rate-limit buckets, login lockout, Turnstile and Telegram")
class ClientIpResolverTest {

    private static final String REMOTE_ADDR = "10.1.2.3";
    private static final String CLIENT = "203.0.113.7";

    private final ClientIpResolver trusting = new ClientIpResolver(new ClientIpProperties(true));
    private final ClientIpResolver untrusting = new ClientIpResolver(new ClientIpProperties(false));

    private final Logger logger = (Logger) LoggerFactory.getLogger(ClientIpResolver.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void attach() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    private static MockHttpServletRequest request(String... realIpLines) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(REMOTE_ADDR);
        for (String line : realIpLines) {
            request.addHeader("X-Real-IP", line);
        }
        return request;
    }

    private List<String> errors() {
        return appender.list.stream().filter(e -> e.getLevel() == Level.ERROR)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    @DisplayName("one X-Real-IP address is the key")
    void should_useRealIp_when_oneValidLine() {
        assertThat(trusting.resolve(request(CLIENT))).isEqualTo(CLIENT);
        assertThat(errors()).isEmpty();
    }

    @ParameterizedTest(name = "X-Forwarded-For <{0}>")
    @ValueSource(strings = {"6.6.6.6", "6.6.6.6, 198.51.100.1", "203.0.113.7", "", "not-an-ip"})
    @DisplayName("X-Forwarded-For is ignored in every form, with and without X-Real-IP")
    void should_ignoreForwardedFor_when_anyForm(String forwardedFor) {
        MockHttpServletRequest with = request(CLIENT);
        with.addHeader("X-Forwarded-For", forwardedFor);
        MockHttpServletRequest without = request();
        without.addHeader("X-Forwarded-For", forwardedFor);

        assertThat(trusting.resolve(with)).isEqualTo(CLIENT);
        assertThat(trusting.resolve(without)).isEqualTo(REMOTE_ADDR);
    }

    @ParameterizedTest(name = "X-Real-IP <{0}>")
    @ValueSource(strings = {"", "  ", "203.0.113.7, 198.51.100.1", "203.0.113.7:443", "[2001:db8::1]:443",
            "example.com", "fe80::1%eth0", "999.1.1.1", "1.2.3", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"})
    @DisplayName("a value that is not one address falls back to the socket address")
    void should_useRemoteAddr_when_realIpNotAnAddress(String value) {
        assertThat(trusting.resolve(request(value))).isEqualTo(REMOTE_ADDR);
    }

    @Test
    @DisplayName("two X-Real-IP lines fall back to the socket address")
    void should_useRemoteAddr_when_twoRealIpLines() {
        assertThat(trusting.resolve(request(CLIENT, "198.51.100.1"))).isEqualTo(REMOTE_ADDR);
    }

    @ParameterizedTest(name = "<{0}> -> {1}")
    @CsvSource({
            "2001:db8::7,                             2001:db8:0:0:0:0:0:7",
            "2001:DB8::7,                             2001:db8:0:0:0:0:0:7",
            "2001:0db8:0000:0000:0000:0000:0000:0007, 2001:db8:0:0:0:0:0:7",
            "::ffff:203.0.113.7,                      203.0.113.7",
            "' 203.0.113.7 ',                         203.0.113.7"
    })
    @DisplayName("IPv6 spellings and IPv4-mapped IPv6 give one key")
    void should_canonicalise_when_differentNotation(String notation, String expected) {
        assertThat(trusting.resolve(request(notation))).isEqualTo(expected);
    }

    @ParameterizedTest(name = "CF-Connecting-IP <{0}>")
    @ValueSource(strings = {"198.51.100.1", "", "junk", "2001:db8::1"})
    @DisplayName("any CF-Connecting-IP, alone or beside X-Real-IP, is the shared 0.0.0.0")
    void should_useSharedAddress_when_cfConnectingIpPresent(String value) {
        MockHttpServletRequest alone = request();
        alone.addHeader("CF-Connecting-IP", value);
        MockHttpServletRequest beside = request(CLIENT);
        beside.addHeader("CF-Connecting-IP", value);

        assertThat(trusting.resolve(alone)).isEqualTo("0.0.0.0");
        assertThat(trusting.resolve(beside)).isEqualTo("0.0.0.0");
        assertThat(errors()).isEmpty();
    }

    @Test
    @DisplayName("trust off ignores all three headers and reports nothing")
    void should_useSocketAddressOnly_when_forwardedHeadersNotTrusted() {
        MockHttpServletRequest spoofed = request("198.51.100.9");
        spoofed.addHeader("X-Forwarded-For", "6.6.6.6");
        spoofed.addHeader("CF-Connecting-IP", "198.51.100.1");

        assertThat(untrusting.resolve(spoofed)).isEqualTo(REMOTE_ADDR);
        assertThat(untrusting.resolve(request())).isEqualTo(REMOTE_ADDR);
        assertThat(errors()).isEmpty();
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource({"missing, 0", "several, 2", "not-an-address, 1"})
    @DisplayName("an unusable header writes one ERROR naming only the kind")
    void should_reportKindOnce_when_headerUnusable(String kind, int lines) {
        String[] values = IntStream.range(0, lines).mapToObj(i -> "MARKERSECRET" + i).toArray(String[]::new);

        trusting.resolve(request(values));
        trusting.resolve(request(values));

        assertThat(errors()).singleElement().asString().contains("kind=" + kind)
                .doesNotContain("MARKERSECRET", REMOTE_ADDR);
    }

    @Test
    @DisplayName("eight parallel threads write one ERROR")
    void should_reportOnce_when_eightThreadsHitTheFallback() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return trusting.resolve(request());
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(errors()).hasSize(1);
    }

    // ── Phone-first hardening B10 (AUTH-D27 e) — one per-client key for the login bucket and lockout ──

    @Test
    @DisplayName("should_keyOnSlash64_when_ipv6")
    void should_keyOnSlash64_when_ipv6() {
        String first = ClientIpResolver.prefixKey("2001:db8:1:2::1");
        String rotated = ClientIpResolver.prefixKey("2001:db8:1:2:ffff:ffff:ffff:fffe");
        String otherPrefix = ClientIpResolver.prefixKey("2001:db8:1:3::1");

        org.assertj.core.api.Assertions.assertThat(first).isEqualTo("2001:db8:1:2:0:0:0:0/64").isEqualTo(rotated);
        org.assertj.core.api.Assertions.assertThat(otherPrefix).isNotEqualTo(first);
    }

    @Test
    @DisplayName("should_keepAddress_when_ipv4OrNotAnIpLiteral")
    void should_keepAddress_when_ipv4OrNotAnIpLiteral() {
        org.assertj.core.api.Assertions.assertThat(ClientIpResolver.prefixKey("203.0.113.7")).isEqualTo("203.0.113.7");
        org.assertj.core.api.Assertions.assertThat(ClientIpResolver.prefixKey("not-an-ip")).isEqualTo("not-an-ip");
        org.assertj.core.api.Assertions.assertThat(ClientIpResolver.prefixKey("2001:db8:0:0:0:0:0:0/64"))
                .isEqualTo("2001:db8:0:0:0:0:0:0/64");
        org.assertj.core.api.Assertions.assertThat(ClientIpResolver.prefixKey("::1")).isEqualTo("0:0:0:0:0:0:0:1");
    }
}
