package com.beautica.notification.sms;

import com.beautica.config.SmsClubProperties;
import com.beautica.notification.sms.SmsClubBalanceClient.BalanceResult;
import com.beautica.notification.sms.SmsClubBalanceClient.Failed;
import com.beautica.notification.sms.SmsClubBalanceClient.Ok;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.concurrent.CancellationException;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

@DisplayName("SmsClubBalanceClient — WireMock-stubbed SMSClub balance endpoint (phase 669)")
class SmsClubBalanceClientTest {

    private static final String TOKEN = "smsclub-balance-secret-token";
    private static final String PATH = "/sms/balance";
    /** Generous so a cold JVM / slow CI runner never turns a normal stubbed response into a timeout. */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    /** Only the timeout test uses this; the stub delays 3s, so it fires deterministically. */
    private static final Duration SHORT_READ_TIMEOUT = Duration.ofMillis(300);
    /**
     * R1 "parse is fast" bound. Expanding a 1e999999999 BigDecimal takes minutes or OOMs, so 5s still catches it,
     * while a loaded CI runner can no longer trip a warm fetch + parse past it (1s did, under CPU load).
     */
    private static final Duration PARSE_BOUND = Duration.ofSeconds(5);

    private WireMockServer wireMock;
    private SmsClubBalanceClient client;

    @BeforeEach
    void setUp() {
        wireMock = new WireMockServer(options().dynamicPort());
        wireMock.start();
        client = clientWithReadTimeout(READ_TIMEOUT);
    }

    private SmsClubBalanceClient clientWithReadTimeout(Duration readTimeout) {
        SmsClubProperties props = new SmsClubProperties();
        props.setToken(TOKEN);
        props.setBalanceUrl(wireMock.baseUrl() + PATH);
        props.setReadTimeout(readTimeout);
        return new SmsClubBalanceClient(RestClient.builder(), props);
    }

    /** Pays the cold-start cost (class loading, connection) outside the {@link #PARSE_BOUND} "parse is fast" bound. */
    private void warmUp() {
        stub(200, "{\"success_request\":{\"info\":{\"money\":\"1\"}}}");
        client.fetch();
    }

    @AfterEach
    void tearDown() {
        wireMock.stop();
    }

    private void stub(int status, String body) {
        wireMock.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(status)
                .withHeader("Content-Type", "application/json").withBody(body)));
    }

    @Test
    @DisplayName("money as a string is parsed")
    void should_returnOk_when_moneyIsString() {
        stub(200, "{\"success_request\":{\"info\":{\"money\":\"812.18\",\"currency\":\"UAH\"}}}");

        BalanceResult result = client.fetch();

        assertThat(result).isEqualTo(new Ok(new BigDecimal("812.18")));
    }

    @Test
    @DisplayName("money as a JSON number is parsed")
    void should_returnOk_when_moneyIsNumber() {
        stub(200, "{\"success_request\":{\"info\":{\"money\":812.18,\"currency\":\"UAH\"}}}");

        BalanceResult result = client.fetch();

        assertThat(result).isEqualTo(new Ok(new BigDecimal("812.18")));
    }

    @Test
    @DisplayName("info as an array of one object is parsed")
    void should_returnOk_when_infoIsArray() {
        stub(200, "{\"success_request\":{\"info\":[{\"money\":\"8121.1800\",\"currency\":\"UAH\"}]}}");

        BalanceResult result = client.fetch();

        assertThat(result).isInstanceOf(Ok.class);
        assertThat(((Ok) result).uah()).isEqualByComparingTo("8121.18");
    }

    @Test
    @DisplayName("a missing currency is tolerated")
    void should_returnOk_when_currencyIsAbsent() {
        stub(200, "{\"success_request\":{\"info\":{\"money\":\"5\"}}}");

        BalanceResult result = client.fetch();

        assertThat(result).isInstanceOf(Ok.class);
    }

    @Test
    @DisplayName("a non-UAH currency is unexpected_currency")
    void should_returnUnexpectedCurrency_when_currencyIsUsd() {
        stub(200, "{\"success_request\":{\"info\":{\"money\":\"812.18\",\"currency\":\"USD\"}}}");

        BalanceResult result = client.fetch();

        assertThat(result).isEqualTo(new Failed("unexpected_currency", null));
    }

    @Test
    @DisplayName("no money field is unparseable")
    void should_returnUnparseable_when_moneyIsMissing() {
        stub(200, "{\"success_request\":{\"info\":{\"currency\":\"UAH\"}}}");

        BalanceResult result = client.fetch();

        assertThat(result).isEqualTo(new Failed("unparseable", null));
    }

    @Test
    @DisplayName("an HTML body is unparseable")
    void should_returnUnparseable_when_bodyIsHtml() {
        stub(200, "<html><body>Maintenance</body></html>");

        BalanceResult result = client.fetch();

        assertThat(result).isEqualTo(new Failed("unparseable", null));
    }

    @Test
    @DisplayName("a 401 is Failed(http, 401)")
    void should_returnHttp401_when_tokenRejected() {
        stub(401, "{\"error\":\"unauthorized\"}");

        BalanceResult result = client.fetch();

        assertThat(result).isEqualTo(new Failed("http", 401));
    }

    @Test
    @DisplayName("a response slower than the read timeout is Failed(timeout)")
    void should_returnTimeout_when_responseExceedsReadTimeout() {
        wireMock.stubFor(post(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200).withFixedDelay(3000)
                .withBody("{\"success_request\":{\"info\":{\"money\":\"1\"}}}")));

        BalanceResult result = clientWithReadTimeout(SHORT_READ_TIMEOUT).fetch();

        assertThat(result).isEqualTo(new Failed("timeout", null));
    }

    @Test
    @DisplayName("the read-timeout race's bare CancellationException is Failed(timeout), never internal")
    void should_returnTimeout_when_readTimeoutCancelSurfacesAsBareCancellation() {
        SmsClubProperties props = new SmsClubProperties();
        props.setToken(TOKEN);
        props.setBalanceUrl(wireMock.baseUrl() + PATH);
        RestClient.Builder cancelling = RestClient.builder().requestInterceptor((request, body, execution) -> {
            throw new CancellationException();
        });

        BalanceResult result = new SmsClubBalanceClient(cancelling, props).fetch();

        assertThat(result).isEqualTo(new Failed("timeout", null));
    }

    @ParameterizedTest(name = "money text ''{0}'' is unparseable, fast")
    @ValueSource(strings = {"1e999999999", "1e-999999999", "123456789012345678901234567890123"})
    @DisplayName("R1: an extreme exponent or an oversized money text is Failed(unparseable) without a huge BigDecimal")
    void should_returnUnparseable_when_moneyTextIsExtreme(String money) {
        warmUp();
        stub(200, "{\"success_request\":{\"info\":{\"money\":\"" + money + "\"}}}");

        BalanceResult result = assertTimeoutPreemptively(PARSE_BOUND, () -> client.fetch());

        assertThat(result).isEqualTo(new Failed("unparseable", null));
    }

    @Test
    @DisplayName("R1: a numeric money 1e999999999 is Failed(unparseable), fast")
    void should_returnUnparseable_when_moneyNumberHasExtremeExponent() {
        warmUp();
        stub(200, "{\"success_request\":{\"info\":{\"money\":1e999999999}}}");

        BalanceResult result = assertTimeoutPreemptively(PARSE_BOUND, () -> client.fetch());

        assertThat(result).isEqualTo(new Failed("unparseable", null));
    }

    @Test
    @DisplayName("R7: an unexpected RuntimeException is Failed(internal) carrying the exception, never io")
    void should_returnInternal_when_requestSetupThrowsRuntimeException() {
        SmsClubProperties props = new SmsClubProperties();
        props.setToken(TOKEN);
        props.setBalanceUrl("http://[not-a-valid-uri");
        SmsClubBalanceClient broken = new SmsClubBalanceClient(RestClient.builder(), props);

        BalanceResult result = broken.fetch();

        assertThat(result).isInstanceOf(Failed.class);
        Failed failed = (Failed) result;
        assertThat(failed.cause()).isEqualTo("internal");
        assertThat(failed.error()).isNotNull();
    }

    @Test
    @DisplayName("the request is POST /sms/balance with the Bearer token and an empty JSON array body")
    void should_postBearerRequest_when_fetching() {
        stub(200, "{\"success_request\":{\"info\":{\"money\":\"1\"}}}");

        client.fetch();

        wireMock.verify(1, postRequestedFor(urlEqualTo(PATH))
                .withHeader("Authorization", equalTo("Bearer " + TOKEN))
                .withRequestBody(equalTo("[]")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @ValueSource(strings = {"{\"success_request\":{\"info\":{\"money\":1e400}}}", "{\"success_request\":"})
    @DisplayName("phase 710: a number too large for a double, and broken JSON, are unparseable")
    void should_returnUnparseable_when_numberOverflowsOrJsonIsBroken(String body) {
        stub(200, body);

        assertThat(client.fetch()).isEqualTo(new Failed("unparseable", null));
    }

    @Test
    @DisplayName("phase 710: a currency that is an object is unexpected_currency, unknown fields ignored")
    void should_returnUnexpectedCurrency_when_currencyIsObject() {
        stub(200, "{\"success_request\":{\"info\":{\"money\":\"1\",\"currency\":{}}},\"new\":1}");

        assertThat(client.fetch()).isEqualTo(new Failed("unexpected_currency", null));
    }
}
