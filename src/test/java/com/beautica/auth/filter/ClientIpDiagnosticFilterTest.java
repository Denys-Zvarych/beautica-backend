package com.beautica.auth.filter;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.beautica.config.ClientIpProperties;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockFilterConfig;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ClientIpDiagnosticFilterTest {

    private static final String CODE = "abc123def456";
    private static final String PATH = "/api/v1/app/config";

    private final Logger logger = (Logger) LoggerFactory.getLogger(ClientIpDiagnosticFilter.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final LoadingCache<String, Bucket> buckets = Caffeine.newBuilder().build(key -> Bucket.builder()
            .addLimit(Bandwidth.builder().capacity(60).refillIntervally(60, Duration.ofMinutes(1)).build())
            .build());
    private final ClientIpResolver resolver =
            new ClientIpResolver(ClientIpProperties.trustingForwardedHeaders());

    private ClientIpDiagnosticFilter filter;

    @BeforeEach
    void setUp() {
        appender.start();
        logger.addAppender(appender);
        filter = filter(resolver, "replica1-xyz");
    }

    @AfterEach
    void detach() {
        logger.detachAppender(appender);
    }

    private ClientIpDiagnosticFilter filter(ClientIpResolver r, String replica) {
        return new ClientIpDiagnosticFilter(CODE, r, ClientIpProperties.trustingForwardedHeaders(), buckets, 60,
                replica);
    }

    private static MockHttpServletRequest get(String diag) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", PATH);
        request.setRemoteAddr("100.64.0.7");
        if (diag != null) {
            request.setQueryString("diag=" + diag);
        }
        return request;
    }

    private List<String> output() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private String run(MockHttpServletRequest request) throws Exception {
        filter.doFilter(request, new MockHttpServletResponse(), (rq, rs) -> { });
        assertThat(output()).hasSize(1);
        return output().get(0);
    }

    @Test
    @DisplayName("a tagged GET writes one line with the fields in order")
    void should_writeFieldsInOrder_when_tagged() throws Exception {
        MockHttpServletRequest request = get(CODE + "-home1");
        request.addHeader("X-Forwarded-For", "203.0.113.5, 198.51.100.9");
        request.addHeader("X-Real-IP", "203.0.113.5");
        request.addHeader("X-Railway-Edge", "ams1");

        String line = run(request);

        String ip = "[0-9.]+\\.x#[0-9a-f]{6}";
        assertThat(line).matches("CLIENT_IP_DIAG n=1 tag=home1 status=200 bearer=no trust=true cap=60 left=none keys=0 "
                + "replica=replica1 boot=[0-9a-f]{6} peer=" + ip + " used=" + ip + " xffLines=1 xff=2\\[" + ip + ","
                + ip + "] real=" + ip + " envoy=- cf=- trueClient=- fastly=- forwarded=no other=\\[] edge=ams1");
    }

    @Test
    @DisplayName("reading a missing bucket creates none")
    void should_leaveCacheEmpty_when_noBucketExists() throws Exception {
        String line = run(get(CODE + "-a"));

        assertThat(line).contains(" left=none ");
        assertThat(buckets.asMap()).isEmpty();
    }

    @Test
    @DisplayName("an existing bucket is read without taking a token")
    void should_reportTokensWithoutTakingOne_when_bucketExists() throws Exception {
        buckets.get("100.64.0.7").tryConsume(2);

        String line = run(get(CODE + "-a"));

        assertThat(line).contains(" left=58 ").contains(" keys=1 ");
        assertThat(buckets.get("100.64.0.7").getAvailableTokens()).isEqualTo(58);
    }

    @Test
    @DisplayName("no raw input value reaches the log")
    void should_notLeakAnyRawValue_when_everyInputCarriesAMarker() throws Exception {
        String[] headers = {"X-Forwarded-For", "X-Real-IP", "X-Envoy-External-Address", "CF-Connecting-IP",
                "True-Client-IP", "Fastly-Client-IP", "Forwarded", "X-Railway-Edge"};
        MockHttpServletRequest request = get(CODE + "-leak");
        List<String> secrets = new ArrayList<>(List.of(CODE, "SECRETTOKEN", "REPLICASECRET-TAIL", "QUERYSECRET",
                "198.18.77.77"));
        for (int i = 0; i < headers.length; i++) {
            String marker = "MARKER " + i + "\r\nx";
            request.addHeader(headers[i], marker);
            secrets.add("MARKER " + i);
        }
        request.addHeader("X-Other-Address", "198.18.77.77");
        request.addHeader("Authorization", "Bearer SECRETTOKEN");
        filter = filter(resolver, "REPLICAS\nREPLICASECRET-TAIL");
        filter.doFilter(get(CODE + "-leak&q=QUERYSECRET"), new MockHttpServletResponse(), (rq, rs) -> { });

        filter.doFilter(request, new MockHttpServletResponse(), (rq, rs) -> { });

        assertThat(output()).hasSize(1);
        assertThat(output().get(0)).contains("bearer=yes").contains("x-other-address:198.18.77.x#")
                .contains("replica=REPLICAS").doesNotContain("\n").doesNotContain("\r");
        assertThat(String.join("\n", output())).doesNotContain(secrets);
    }

    @Test
    @DisplayName("a chain exception passes through, its message unlogged")
    void should_notLogExceptionMessage_when_chainThrows() {
        ServletException failure = new ServletException("EXCEPTIONSECRET");

        assertThatThrownBy(() -> filter.doFilter(get(CODE + "-a"), new MockHttpServletResponse(),
                (rq, rs) -> {
                    throw failure;
                })).isSameAs(failure);

        assertThat(output()).singleElement().asString().contains(" status=threw ").doesNotContain("EXCEPTIONSECRET");
    }

    @Test
    @DisplayName("a failure while describing logs the class name only")
    void should_logClassNameOnly_when_diagnosticItselfFails() throws Exception {
        ClientIpResolver broken = mock(ClientIpResolver.class);
        when(broken.resolve(any())).thenThrow(new IllegalStateException("EXCEPTIONSECRET"));
        filter = filter(broken, "");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicInteger calls = new AtomicInteger();

        filter.doFilter(get(CODE + "-a"), response, (rq, rs) -> {
            calls.incrementAndGet();
            ((HttpServletResponse) rs).setStatus(429);
        });

        assertThat(calls).hasValue(1);
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(output()).containsExactly("CLIENT_IP_DIAG error=IllegalStateException");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "wrongcode000-a", CODE, CODE + "-", CODE + "-A", CODE + "-aaaaaaaaaaaaaaaaa",
            CODE + "-a\n", CODE + "\n-a", "x" + CODE + "-a",
            CODE + "-a&q=1"})
    @DisplayName("an unselected request logs nothing and uses no line number")
    void should_logNothingAndKeepCounter_when_notSelected(String diag) throws Exception {
        MockHttpServletRequest request = get(diag);
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<Object> seen = new ArrayList<>();
        FilterChain chain = (rq, rs) -> seen.addAll(List.of(rq, rs));

        filter.doFilter(request, response, chain);

        assertThat(seen).containsExactly(request, response);
        assertThat(output()).isEmpty();
        filter.doFilter(get(CODE + "-a"), new MockHttpServletResponse(), (rq, rs) -> { });
        assertThat(output()).singleElement().asString().startsWith("CLIENT_IP_DIAG n=1 ");
    }

    @Test
    @DisplayName("a selected request passes the same objects once")
    void should_passSameObjectsOnce_when_selected() throws Exception {
        MockHttpServletRequest request = get(CODE + "-a");
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<Object> seen = new ArrayList<>();

        filter.doFilter(request, response, (rq, rs) -> seen.addAll(List.of(rq, rs)));

        assertThat(seen).containsExactly(request, response);
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource({"GET, multipart/form-data; boundary=x", "POST, application/x-www-form-urlencoded"})
    @DisplayName("the body and parameters are never read; the chain gets the same objects once")
    void should_neverReadParametersOrBody_when_multipartGetOrPost(String method, String contentType)
            throws IOException, ServletException {
        MockHttpServletRequest original = new MockHttpServletRequest(method, PATH);
        original.setContentType(contentType);
        original.setQueryString("diag=" + CODE + "-a");
        HttpServletRequest request = spy(original);
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<Object> seen = new ArrayList<>();

        filter.doFilter(request, response, (rq, rs) -> seen.addAll(List.of(rq, rs)));

        verify(request, never()).getParameter(any());
        verify(request, never()).getParts();
        verify(request, never()).getInputStream();
        assertThat(seen).containsExactly(request, response);
        assertThat(output()).hasSize("GET".equals(method) ? 1 : 0);
    }

    @Test
    @DisplayName("a failure while reading the tag leaves the request and the answer untouched")
    void should_passThroughAndLogClassName_when_readingTagFails() throws Exception {
        HttpServletRequest request = spy(get(null));
        doThrow(new IllegalStateException("EXCEPTIONSECRET")).when(request).getQueryString();
        MockHttpServletResponse response = new MockHttpServletResponse();
        List<Object> seen = new ArrayList<>();

        filter.doFilter(request, response, (rq, rs) -> {
            seen.addAll(List.of(rq, rs));
            ((HttpServletResponse) rs).setStatus(429);
        });

        assertThat(seen).containsExactly(request, response);
        assertThat(response.getStatus()).isEqualTo(429);
        assertThat(output()).containsExactly("CLIENT_IP_DIAG error=IllegalStateException");
    }

    @Test
    @DisplayName("initialisation writes exactly the start line")
    void should_logOnlyOnLine_when_initialised() throws Exception {
        filter.init(new MockFilterConfig());

        // Spring's own DEBUG "configured for use" line shares the logger name; only INFO and above ship.
        assertThat(appender.list).filteredOn(event -> event.getLevel().isGreaterOrEqual(Level.INFO))
                .extracting(ILoggingEvent::getFormattedMessage)
                .containsExactly("CLIENT_IP_DIAG on");
    }

    @Test
    @DisplayName("hostile or oversized header names never appear")
    void should_omitHeaderNames_when_nameIsHostileOrTooLong() throws Exception {
        String tooLong = "x".repeat(41);
        MockHttpServletRequest request = get(CODE + "-a");
        request.addHeader("x_marker_name", "198.51.100.1");
        request.addHeader(tooLong, "198.51.100.2");

        String line = run(request);

        assertThat(line).contains(" other=[] ").doesNotContain("x_marker_name", tooLong);
    }

    @Test
    @DisplayName("eight forwarded entries are all shown")
    void should_showAllEntries_when_eightForwardedEntries() throws Exception {
        MockHttpServletRequest request = get(CODE + "-a");
        request.addHeader("X-Forwarded-For", ips(8));

        String line = run(request);

        assertThat(line).contains(" xff=8[").doesNotContain("...").contains("198.51.5.x#");
    }

    @Test
    @DisplayName("nine entries show the first and last four")
    void should_showFirstAndLastFour_when_nineForwardedEntries() throws Exception {
        MockHttpServletRequest request = get(CODE + "-a");
        request.addHeader("X-Forwarded-For", ips(9));

        String xff = run(request).split(" xff=")[1].split(" real=")[0];

        assertThat(xff).startsWith("9[198.51.1.x#").contains("198.51.4.x#", ",...,", "198.51.6.x#", "198.51.9.x#")
                .doesNotContain("198.51.5.x");
    }

    private static String ips(int count) {
        return String.join(", ", IntStream.rangeClosed(1, count).mapToObj(i -> "198.51." + i + ".1").toList());
    }

    @Test
    @DisplayName("a repeated header shows three lines and counts the rest")
    void should_joinThreeLinesAndCountRest_when_headerRepeated() throws Exception {
        MockHttpServletRequest request = get(CODE + "-a");
        IntStream.rangeClosed(1, 5).forEach(i -> request.addHeader("X-Real-IP", "198.51." + i + ".1"));

        String real = run(request).split(" real=")[1].split(" envoy=")[0];

        assertThat(real).matches("198\\.51\\.1\\.x#\\w{6}\\|198\\.51\\.2\\.x#\\w{6}\\|198\\.51\\.3\\.x#\\w{6}\\+2");
    }

    @Test
    @DisplayName("five other headers are shown, x-railway first")
    void should_showFiveOtherHeadersRailwayFirst_when_sixPresent() throws Exception {
        MockHttpServletRequest request = get(CODE + "-a");
        for (String name : List.of("x-a", "x-b", "x-c", "x-d", "x-e", "x-railway-z")) {
            request.addHeader(name, "198.51.100.1");
        }
        request.addHeader("x-text", "hello");

        String other = run(request).split(" other=")[1].split(" edge=")[0];

        assertThat(other).startsWith("[x-railway-z:").contains("x-d:").doesNotContain("x-e:", "x-text");
        assertThat(other.split(",")).hasSize(5);
    }

    @Test
    @DisplayName("400 concurrent requests give 300 lines and one stop line")
    void should_writeExactlyThreeHundredLinesAndOneStop_when_fourHundredConcurrentRequests() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger chainCalls = new AtomicInteger();
        try {
            List<Future<?>> futures = IntStream.range(0, 400).<Future<?>>mapToObj(i -> pool.submit(() -> {
                start.await();
                filter.doFilter(get(CODE + "-a"), new MockHttpServletResponse(), (rq, rs) -> chainCalls.incrementAndGet());
                return null;
            })).toList();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(chainCalls).hasValue(400);
        Pattern number = Pattern.compile("^CLIENT_IP_DIAG n=(\\d+) ");
        List<Integer> numbers = output().stream().map(number::matcher).filter(Matcher::find)
                .map(m -> Integer.parseInt(m.group(1))).sorted().toList();
        assertThat(numbers).containsExactlyElementsOf(IntStream.rangeClosed(1, 300).boxed().toList());
        assertThat(output()).hasSize(301)
                .containsOnlyOnce("CLIENT_IP_DIAG stopped after 300 lines, redeploy to reset");
    }
}
