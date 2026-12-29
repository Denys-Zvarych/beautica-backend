package com.beautica.auth.social.apple;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.OutboundTimeouts;
import com.beautica.config.SocialAuthProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * B674 (D4, D7) — Apple's {@code /auth/token} (authorization-code exchange) and {@code /auth/revoke}. Form POSTs with a
 * per-call {@code client_secret} ({@link AppleClientSecretFactory}); JDK client on HTTP/1.1, no redirects, explicit
 * timeouts, an overall deadline and a 64 KiB response cap (B687). A failure is an {@link AppleCallException} with a reason token only — the caller decides how to log it;
 * no code, token, secret or response body is ever logged or put in a message.
 */
@Component
public class AppleAuthClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);
    /**
     * B687 (D7) — defence in depth over the whole call. Which bound fires: a silent server, a stalled body and a slow
     * drip are all cut by {@link #READ_TIMEOUT}, which in Spring 6.2 bounds headers AND body in total (not per gap);
     * this deadline fires only for time the read timeout does not cover (before the JDK request is sent, e.g. a stuck
     * interceptor).
     */
    private static final Duration CALL_DEADLINE = Duration.ofSeconds(10);
    static final int MAX_BODY_BYTES = 64 * 1024;
    private static final ExecutorService CALL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    static final String NO_REFRESH_TOKEN = "no_refresh_token";
    static final String BODY_TOO_LARGE = "body_too_large";

    /** The fields of Apple's token response that matter; the rest is ignored. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TokenResponse(@JsonProperty("id_token") String idToken,
                                @JsonProperty("refresh_token") String refreshToken) {
        /** Credentials — never in a log line. */
        @Override
        public String toString() {
            return "TokenResponse[]";
        }
    }

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final AppleClientSecretFactory secretFactory;
    private final String tokenUrl;
    private final String revokeUrl;

    public AppleAuthClient(RestClient.Builder restClientBuilder, SocialAuthProperties properties,
                           AppleClientSecretFactory secretFactory, ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(OutboundTimeouts.requirePositive("app.auth.social.apple.connect-timeout",
                        CONNECT_TIMEOUT))
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(OutboundTimeouts.requirePositive("app.auth.social.apple.read-timeout", READ_TIMEOUT));
        this.restClient = restClientBuilder.clone().requestFactory(factory).build();
        this.secretFactory = secretFactory;
        this.tokenUrl = properties.apple().tokenUrl();
        this.revokeUrl = properties.apple().revokeUrl();
    }

    /**
     * @param clientId          the bundle ID the code was issued to
     * @param authorizationCode the single-use code from the app
     * @throws AppleCallException any failure (transport, deadline, non-2xx, oversized, empty or unreadable body, no
     *                            refresh token)
     */
    public TokenResponse exchangeCode(String clientId, String authorizationCode) {
        MultiValueMap<String, String> form = form(clientId);
        form.add("code", authorizationCode);
        form.add("grant_type", "authorization_code");
        TokenResponse response = parse(post(tokenUrl, form));
        if (response == null || response.idToken() == null) {
            throw new AppleCallException(ExternalCallFailure.UNREADABLE_RESPONSE, null);
        }
        if (response.refreshToken() == null) {
            throw new AppleCallException(NO_REFRESH_TOKEN, null);
        }
        return response;
    }

    /** @throws AppleCallException any non-2xx or transport failure */
    public void revoke(String clientId, String refreshToken) {
        MultiValueMap<String, String> form = form(clientId);
        form.add("token", refreshToken);
        form.add("token_type_hint", "refresh_token");
        post(revokeUrl, form);
    }

    private MultiValueMap<String, String> form(String clientId) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", clientId);
        form.add("client_secret", secretFactory.create(clientId));
        return form;
    }

    private TokenResponse parse(byte[] body) {
        try {
            return body.length == 0 ? null : objectMapper.readValue(body, TokenResponse.class);
        } catch (JacksonException e) {
            throw new AppleCallException(ExternalCallFailure.UNREADABLE_RESPONSE, null);
        }
    }

    /** One POST under {@link #CALL_DEADLINE}; on a miss the reading thread is interrupted and the call fails. */
    private byte[] post(String url, MultiValueMap<String, String> form) {
        Future<byte[]> call = CALL_EXECUTOR.submit(() -> exchange(url, form));
        try {
            return call.get(CALL_DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            call.cancel(true);
            throw new AppleCallException(ExternalCallFailure.TIMEOUT, null);
        } catch (InterruptedException e) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new AppleCallException(ExternalCallFailure.TIMEOUT, null);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof AppleCallException failure) {
                throw failure;
            }
            throw new AppleCallException(ExternalCallFailure.transportReason(e.getCause()), null);
        }
    }

    private byte[] exchange(String url, MultiValueMap<String, String> form) {
        return restClient.post().uri(url).contentType(MediaType.APPLICATION_FORM_URLENCODED).body(form)
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new AppleCallException("http_" + status, status);
                    }
                    byte[] body = response.getBody().readNBytes(MAX_BODY_BYTES + 1);
                    if (body.length > MAX_BODY_BYTES) {
                        throw new AppleCallException(BODY_TOO_LARGE, null);
                    }
                    return body;
                });
    }
}
