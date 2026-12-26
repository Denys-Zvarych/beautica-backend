package com.beautica.common.security.jwks;

import com.beautica.config.OutboundTimeouts;
import io.jsonwebtoken.security.Jwk;
import io.jsonwebtoken.security.JwkSet;
import io.jsonwebtoken.security.Jwks;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * B671 (D1, D10) — the HTTP {@link JwksKeyCache.KeySource}: JDK client on HTTP/1.1, no redirects, explicit
 * connect/read timeouts (as {@code TurnstileVerifier}), the response body capped at {@link #MAX_BODY_BYTES}, only
 * RSA keys with a {@code kid} kept. Failures carry no body.
 */
public final class JwksHttpSource {

    /** D10 — a JWKS is a few KB; anything bigger is refused. */
    public static final int MAX_BODY_BYTES = 64 * 1024;

    private static final ExecutorService FETCH_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final Pattern MAX_AGE = Pattern.compile("(?i)(?:^|[\\s,])max-age=(\\d{1,10})");

    private JwksHttpSource() {
    }

    /**
     * @param propertyPrefix used only in the timeout validation message, e.g. {@code app.auth.app-check}
     */
    public static JwksKeyCache.KeySource create(RestClient.Builder restClientBuilder, String url,
                                                String propertyPrefix, Duration connectTimeout,
                                                Duration readTimeout) {
        HttpClient httpClient = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(OutboundTimeouts.requirePositive(propertyPrefix + ".connect-timeout", connectTimeout))
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(OutboundTimeouts.requirePositive(propertyPrefix + ".read-timeout", readTimeout));
        RestClient restClient = restClientBuilder.clone().requestFactory(requestFactory).build();
        Duration deadline = connectTimeout.plus(readTimeout);
        return () -> fetchWithin(deadline, restClient, url);
    }

    /**
     * The request timeout only covers the response headers, so a server trickling the body could hold the fetch (and
     * the cache lock) indefinitely. The whole fetch therefore runs under one overall deadline; on a miss the reading
     * thread is interrupted and the fetch fails.
     */
    private static JwksKeyCache.Fetched fetchWithin(Duration deadline, RestClient restClient, String url) {
        Future<JwksKeyCache.Fetched> future = FETCH_EXECUTOR.submit(() -> fetch(restClient, url));
        try {
            return future.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException("jwks fetch deadline exceeded");
        } catch (InterruptedException e) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("jwks fetch interrupted");
        } catch (ExecutionException e) {
            throw e.getCause() instanceof RuntimeException re ? re : new IllegalStateException(e.getCause());
        }
    }

    private static JwksKeyCache.Fetched fetch(RestClient restClient, String url) {
        return restClient.get()
                .uri(url)
                .accept(MediaType.APPLICATION_JSON)
                .exchange((request, response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new IllegalStateException("jwks http status " + response.getStatusCode().value());
                    }
                    String body = readCapped(response.getBody());
                    Optional<Duration> maxAge = parseMaxAge(response.getHeaders().getFirst("Cache-Control"));
                    return new JwksKeyCache.Fetched(parseKeys(body), maxAge);
                });
    }

    static String readCapped(InputStream in) {
        try {
            byte[] bytes = in.readNBytes(MAX_BODY_BYTES + 1);
            if (bytes.length > MAX_BODY_BYTES) {
                throw new IllegalStateException("jwks body too large");
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Optional<Duration> parseMaxAge(String cacheControl) {
        if (cacheControl == null) {
            return Optional.empty();
        }
        Matcher m = MAX_AGE.matcher(cacheControl);
        return m.find() ? Optional.of(Duration.ofSeconds(Long.parseLong(m.group(1)))) : Optional.empty();
    }

    static Map<String, PublicKey> parseKeys(String body) {
        if (body == null || body.isBlank()) {
            throw new IllegalStateException("empty jwks body");
        }
        JwkSet set = Jwks.setParser().build().parse(body);
        Map<String, PublicKey> keys = new HashMap<>();
        for (Jwk<?> jwk : set.getKeys()) {
            if (jwk.getId() != null && jwk.toKey() instanceof RSAPublicKey rsa) {
                keys.put(jwk.getId(), rsa);
            }
        }
        if (keys.isEmpty()) {
            throw new IllegalStateException("jwks has no RSA keys");
        }
        return Map.copyOf(keys);
    }
}
