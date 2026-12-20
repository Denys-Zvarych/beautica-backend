package com.beautica.auth.social.apple;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.OutboundTimeouts;
import com.beautica.config.SocialAuthProperties;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * B674 (D4, D7) — Apple's {@code /auth/token} (authorization-code exchange) and {@code /auth/revoke}. Form POSTs with a
 * per-call {@code client_secret} ({@link AppleClientSecretFactory}); JDK client on HTTP/1.1, no redirects, explicit
 * timeouts. A failure is an {@link AppleCallException} with a reason token only — the caller decides how to log it;
 * no code, token, secret or response body is ever logged or put in a message.
 */
@Component
public class AppleAuthClient {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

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
    private final AppleClientSecretFactory secretFactory;
    private final String tokenUrl;
    private final String revokeUrl;

    public AppleAuthClient(RestClient.Builder restClientBuilder, SocialAuthProperties properties,
                           AppleClientSecretFactory secretFactory) {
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
     * @throws AppleCallException any failure (transport, non-2xx, empty or unreadable body)
     */
    public TokenResponse exchangeCode(String clientId, String authorizationCode) {
        MultiValueMap<String, String> form = form(clientId);
        form.add("code", authorizationCode);
        form.add("grant_type", "authorization_code");
        TokenResponse response = post(tokenUrl, form, TokenResponse.class);
        if (response == null || response.idToken() == null || response.refreshToken() == null) {
            throw new AppleCallException(ExternalCallFailure.UNREADABLE_RESPONSE, null);
        }
        return response;
    }

    /** @throws AppleCallException any non-2xx or transport failure */
    public void revoke(String clientId, String refreshToken) {
        MultiValueMap<String, String> form = form(clientId);
        form.add("token", refreshToken);
        form.add("token_type_hint", "refresh_token");
        post(revokeUrl, form, Void.class);
    }

    private MultiValueMap<String, String> form(String clientId) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", clientId);
        form.add("client_secret", secretFactory.create(clientId));
        return form;
    }

    private <T> T post(String url, MultiValueMap<String, String> form, Class<T> type) {
        try {
            return restClient.post().uri(url).contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form).retrieve().body(type);
        } catch (RestClientResponseException e) {
            throw new AppleCallException("http_" + e.getStatusCode().value(), e.getStatusCode().value());
        } catch (RestClientException | java.util.concurrent.CancellationException e) {
            throw new AppleCallException(ExternalCallFailure.transportReason(e), null);
        }
    }
}
