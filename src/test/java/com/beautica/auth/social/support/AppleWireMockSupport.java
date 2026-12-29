package com.beautica.auth.social.support;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

/**
 * B674 shared fixture — the only network an Apple IT touches: Apple's JWKS, {@code /auth/token} and
 * {@code /auth/revoke} on one dynamic-port WireMock (never the real Apple). POST bodies are form-encoded, so the
 * recorded requests are exposed as decoded field maps ({@link #revokeForms()}, {@link #tokenForms()}).
 */
public final class AppleWireMockSupport {

    public static final String JWKS_PATH = "/apple/keys";
    public static final String TOKEN_PATH = "/apple/auth/token";
    public static final String REVOKE_PATH = "/apple/auth/revoke";
    private static final ObjectMapper JSON = tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();

    private final WireMockServer server = new WireMockServer(options().dynamicPort());

    public AppleWireMockSupport() {
        server.start();
    }

    public String jwksUrl() {
        return server.baseUrl() + JWKS_PATH;
    }

    public String tokenUrl() {
        return server.baseUrl() + TOKEN_PATH;
    }

    public String revokeUrl() {
        return server.baseUrl() + REVOKE_PATH;
    }

    /** Clears stubs and the request journal, then serves the JWKS and a 200 for revoke (the per-test default). */
    public void reset(String jwksJson) {
        server.resetAll();
        server.stubFor(get(urlEqualTo(JWKS_PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody(jwksJson)));
        revokeReturns(200);
    }

    /** {@code /auth/token} answers 200 with this id_token and refresh token. */
    public void tokenReturns(String idToken, String refreshToken) {
        server.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json")
                .withBody("{\"access_token\":\"a\",\"token_type\":\"Bearer\",\"expires_in\":3600,\"refresh_token\":\""
                        + refreshToken + "\",\"id_token\":\"" + idToken + "\"}")));
    }

    /** {@code /auth/token} answers 200 with an id_token but no refresh token. */
    public void tokenReturnsWithoutRefreshToken(String idToken) {
        server.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"id_token\":\"" + idToken + "\"}")));
    }

    /** {@code /auth/token} answers only after {@code delayMillis} (beyond the client's read timeout). */
    public void tokenHangs(int delayMillis) {
        server.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withStatus(200)
                .withFixedDelay(delayMillis)));
    }

    /** Apple's JWKS answers 500. */
    public void jwksFails() {
        server.stubFor(get(urlEqualTo(JWKS_PATH)).willReturn(aResponse().withStatus(500)));
    }

    public void tokenFails(int status) {
        server.stubFor(post(urlEqualTo(TOKEN_PATH)).willReturn(aResponse().withStatus(status)
                .withBody("{\"error\":\"invalid_grant\"}")));
    }

    public void revokeReturns(int status) {
        server.stubFor(post(urlEqualTo(REVOKE_PATH)).willReturn(aResponse().withStatus(status)));
    }

    /** {@code /auth/revoke} answers 200 after {@code delayMillis} (holds a job pass open). */
    public void revokeSlowly(int delayMillis) {
        server.stubFor(post(urlEqualTo(REVOKE_PATH)).willReturn(aResponse().withStatus(200)
                .withFixedDelay(delayMillis)));
    }

    public int jwksCount() {
        return server.findAll(com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor(urlEqualTo(JWKS_PATH))).size();
    }

    public int revokeCount() {
        return server.findAll(postRequestedFor(urlEqualTo(REVOKE_PATH))).size();
    }

    public int tokenCount() {
        return server.findAll(postRequestedFor(urlEqualTo(TOKEN_PATH))).size();
    }

    public List<Map<String, String>> revokeForms() {
        return forms(REVOKE_PATH);
    }

    public List<Map<String, String>> tokenForms() {
        return forms(TOKEN_PATH);
    }

    /** Claims of a JWT payload, unverified — enough to read a {@code client_secret}'s {@code sub} / {@code iss}. */
    public static JsonNode claimsOf(String jwt) {
        try {
            return JSON.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
        } catch (tools.jackson.core.JacksonException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<Map<String, String>> forms(String path) {
        return server.findAll(postRequestedFor(urlEqualTo(path))).stream().map(AppleWireMockSupport::form).toList();
    }

    private static Map<String, String> form(LoggedRequest request) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String pair : request.getBodyAsString().split("&")) {
            String[] kv = pair.split("=", 2);
            fields.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(kv.length > 1 ? kv[1] : "", StandardCharsets.UTF_8));
        }
        return fields;
    }

    public void stop() {
        server.stop();
    }
}
