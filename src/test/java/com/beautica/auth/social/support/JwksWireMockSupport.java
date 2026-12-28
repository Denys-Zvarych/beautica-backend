package com.beautica.auth.social.support;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/**
 * B671 shared fixture — a WireMock server that serves, rotates or fails a JWKS (dynamic port, never a fixed one).
 * The only network a social-sign-in test may touch (see {@code NoRealProviderNetworkTest}). Call {@link #stop()}
 * in {@code @AfterEach}/{@code @AfterAll}.
 */
public final class JwksWireMockSupport {

    public static final String PATH = "/certs";

    private final WireMockServer server = new WireMockServer(options().dynamicPort());

    public JwksWireMockSupport() {
        server.start();
    }

    /** Full URL of {@link #PATH}, or of {@code path}. */
    public String url() {
        return url(PATH);
    }

    public String url(String path) {
        return server.baseUrl() + path;
    }

    public void serve(String jwksJson) {
        serve(PATH, jwksJson, null);
    }

    /** Serves {@code jwksJson} with {@code Cache-Control: max-age=<n>} (null = no header). */
    public void serve(String path, String jwksJson, Integer maxAgeSeconds) {
        var response = aResponse().withStatus(200).withHeader("Content-Type", "application/json").withBody(jwksJson);
        if (maxAgeSeconds != null) {
            response.withHeader("Cache-Control", "public, max-age=" + maxAgeSeconds + ", must-revalidate");
        }
        server.stubFor(get(urlEqualTo(path)).willReturn(response));
    }

    /** Slow answer, to hold N parallel cold callers on one in-flight fetch. */
    public void serveSlowly(String jwksJson, int delayMillis) {
        server.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(jwksJson).withFixedDelay(delayMillis)));
    }

    /** Headers at once, then the body trickled in chunks over {@code totalMillis} — a slow-loris style server. */
    public void serveDribbled(String jwksJson, int chunks, int totalMillis) {
        server.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(jwksJson)
                .withChunkedDribbleDelay(chunks, totalMillis)));
    }

    /** Every request fails with HTTP 500. */
    public void fail() {
        server.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(500)));
    }

    /** A 200 body of {@code bytes} bytes, to exercise the body cap. */
    public void serveBodyOfSize(int bytes) {
        server.stubFor(get(urlEqualTo(PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("x".repeat(bytes))));
    }

    public int requestCount() {
        return requestCount(PATH);
    }

    public int requestCount(String path) {
        return server.findAll(getRequestedFor(urlEqualTo(path))).size();
    }

    /** Every request the server received, on any path or method. */
    public List<LoggedRequest> requests() {
        return server.findAll(anyRequestedFor(anyUrl()));
    }

    public void stop() {
        server.stop();
    }
}
