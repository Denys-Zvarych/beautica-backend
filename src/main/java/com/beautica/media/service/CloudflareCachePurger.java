package com.beautica.media.service;

import com.beautica.common.observability.ExternalCallFailure;
import com.beautica.config.CloudflareCdnProperties;
import com.beautica.notification.mail.BrevoRestClients;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.ObjectReader;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Phase 417 — purges deleted media URLs from the Cloudflare edge cache ({@code POST /zones/{zone}/purge_cache}).
 *
 * <p>Uploads carry {@code R2StorageService.IMMUTABLE_CACHE_CONTROL} (7-day edge TTL), so without a purge a deleted
 * object keeps being served from the edge for up to 7 days. {@code R2StorageService#deleteFiles} — the single
 * choke point for deleting once-served blobs — hands the public URLs of the keys it actually deleted here.
 *
 * <p><b>Disabled mode:</b> blank {@code app.cloudflare-cdn.zone-id} or {@code purge-token}. Never throws, never
 * fails boot; one startup line (ERROR when R2 is enabled, since deleted media then stays edge-cached up to 7 d,
 * otherwise INFO) and {@link #purgeUrls} becomes a DEBUG-logged no-op.
 *
 * <p><b>Best effort, never throws.</b> At most {@value #MAX_URLS_PER_REQUEST} URLs per request. Success is HTTP 200
 * with {@code "success":true}. A 429, a 5xx or a transport failure is retried ONCE after the retry delay (1 s);
 * any remaining failure increments {@value #FAILED_METRIC} by the chunk size and logs a WARN carrying only the URL
 * count and the Cloudflare error code — never a URL (keys embed entity UUIDs), never the token. Purged URLs
 * increment {@value #PURGED_METRIC}.
 *
 * <p><b>Circuit breaker</b> ({@link PurgeCircuitBreaker}): after 3 consecutive chunks end in a transport / 5xx /
 * 429 failure, purges are skipped for 60 s — no HTTP, {@value #FAILED_METRIC} incremented by the skipped URL
 * count, at most one WARN per open window — so a Cloudflare outage cannot pin the 2-thread blob-purge pool. The
 * first chunk after the window (the trial) is sent once, without the retry; a failed trial re-opens the circuit.
 *
 * <p><b>Second clearing</b> (phase 771): {@link #purgeUrls} remembers every address it sent (or skipped) in a
 * {@link SecondPurgeQueue}; {@link SecondEdgePurgeJob} clears them again through {@link #purgeAgain}, which has its own
 * circuit breaker so that its failures never hold up a first clearing.
 *
 * <p><b>Transport</b> ({@link BrevoRestClients}): Boot's customizers are bypassed (no logging/Sentry interceptor
 * can see the {@code Authorization} header), JDK client, HTTP/1.1, redirects never followed (a 3xx must not
 * re-send the Bearer token elsewhere), connect/read timeouts from {@link CloudflareCdnProperties}.
 */
@Slf4j
@Component
public class CloudflareCachePurger {

    static final String PURGED_METRIC = "beautica.cdn_purge.purged.urls";
    static final String FAILED_METRIC = "beautica.cdn_purge.failed.urls";
    static final int MAX_URLS_PER_REQUEST = 100;
    static final Duration DEFAULT_RETRY_DELAY = Duration.ofSeconds(1);

    /** Cloudflare's purge answer is a few hundred bytes; anything past this cap is not read (audit-fix cycle 1). */
    static final int MAX_RESPONSE_BYTES = 4096;
    private static final ObjectReader RESPONSE_READER = JsonMapper.builderWithJackson2Defaults()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build().readerFor(PurgeResponse.class);
    private static final String PURGE_PATH = "/zones/{zoneId}/purge_cache";
    private static final String SERVICE = "cdn-purge";
    private static final String OP_PURGE = "purge";
    private static final String CONNECT_PROPERTY = "app.cloudflare-cdn.connect-timeout";
    private static final String READ_PROPERTY = "app.cloudflare-cdn.read-timeout";

    private final boolean enabled;
    private final String zoneId;
    private final String bearerHeader;
    private final RestClient restClient;
    private final Duration retryDelay;
    private final Counter purgedUrls;
    private final Counter failedUrls;
    private final PurgeCircuitBreaker breaker;
    private final PurgeCircuitBreaker secondBreaker;
    private final SecondPurgeQueue secondPurges;

    @Autowired
    public CloudflareCachePurger(CloudflareCdnProperties props,
                                 @Value("${app.cloudflare-r2.enabled:false}") boolean r2Enabled,
                                 MeterRegistry meterRegistry,
                                 ObjectProvider<ObservationRegistry> observationRegistry,
                                 Clock clock) {
        this(props, r2Enabled, meterRegistry, BrevoRestClients.cleanBuilder(observationRegistry), DEFAULT_RETRY_DELAY,
                clock);
    }

    /** Test seam: a plain builder, a short retry delay (tests never sleep a full second) and a pinned clock. */
    CloudflareCachePurger(CloudflareCdnProperties props, boolean r2Enabled, MeterRegistry meterRegistry,
                          RestClient.Builder builder, Duration retryDelay, Clock clock) {
        this.enabled = props.purgeConfigured();
        this.zoneId = props.zoneId();
        this.bearerHeader = "Bearer " + props.purgeToken();
        this.retryDelay = retryDelay;
        this.breaker = new PurgeCircuitBreaker(clock);
        this.secondBreaker = new PurgeCircuitBreaker(clock);
        this.secondPurges = new SecondPurgeQueue(clock);
        this.restClient = enabled
                ? BrevoRestClients.build(builder, props.apiBaseUrl(),
                        BrevoRestClients.httpClient(CONNECT_PROPERTY, props.connectTimeout()),
                        READ_PROPERTY, props.readTimeout())
                : null;
        this.purgedUrls = Counter.builder(PURGED_METRIC)
                .description("Media URLs purged from the Cloudflare edge cache")
                .baseUnit("urls")
                .register(meterRegistry);
        this.failedUrls = Counter.builder(FAILED_METRIC)
                .description("Media URLs in failed Cloudflare edge-cache clearing tries, first and second")
                .baseUnit("urls")
                .register(meterRegistry);
        logMode(r2Enabled);
    }

    /** {@code true} when both zone id and purge token are configured. */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Purges {@code urls} from the edge cache, in chunks of {@value #MAX_URLS_PER_REQUEST}, then queues them for the
     * second clearing. No-op for an empty input or in disabled mode. Never throws.
     */
    public void purgeUrls(Collection<String> urls) {
        if (urls == null || urls.isEmpty()) {
            return;
        }
        if (!enabled) {
            log.debug("Cloudflare cache purge disabled; skipped {} URL(s)", urls.size());
            return;
        }
        List<String> distinct = urls.stream().distinct().toList();
        Set<String> notConfirmed = new HashSet<>(send(distinct, breaker, true, () -> true));
        queueSecondClearing(distinct, notConfirmed);
    }

    /**
     * The second clearing of addresses taken from {@link #secondPurges()}; queues nothing.
     *
     * @param retry whether a retryable failure is sent once more
     * @param goOn  asked before each request; {@code false} stops the sending
     * @return the addresses Cloudflare did not confirm, skipped and unsent ones included
     */
    List<String> purgeAgain(List<String> urls, boolean retry, BooleanSupplier goOn) {
        return send(urls, secondBreaker, retry, goOn);
    }

    SecondPurgeQueue secondPurges() {
        return secondPurges;
    }

    private void queueSecondClearing(List<String> urls, Set<String> notConfirmed) {
        int lost = secondPurges.add(urls.stream().filter(url -> !notConfirmed.contains(url)).toList(), true)
                + secondPurges.add(urls.stream().filter(notConfirmed::contains).toList(), false);
        if (lost > 0) {
            log.warn("event=cdn_second_purge_lost urls={} reason={}", lost,
                    secondPurges.isClosed() ? "shutdown" : "queue_full");
        }
    }

    private List<String> send(List<String> urls, PurgeCircuitBreaker circuit, boolean retry, BooleanSupplier goOn) {
        List<String> notConfirmed = new ArrayList<>();
        for (int i = 0; i < urls.size(); i += MAX_URLS_PER_REQUEST) {
            if (!goOn.getAsBoolean()) {
                notConfirmed.addAll(urls.subList(i, urls.size()));
                break;
            }
            List<String> chunk = urls.subList(i, Math.min(i + MAX_URLS_PER_REQUEST, urls.size()));
            if (!purgeChunk(chunk, circuit, retry)) {
                notConfirmed.addAll(chunk);
            }
        }
        return notConfirmed;
    }

    /** @return {@code true} when Cloudflare confirmed the chunk. */
    private boolean purgeChunk(List<String> chunk, PurgeCircuitBreaker circuit, boolean retry) {
        if (circuit.isOpen()) {
            skipWhileOpen(circuit, chunk.size());
            return false;
        }
        boolean trial = circuit.isTrial();
        Outcome outcome = sendOnce(chunk);
        if (retry && outcome.retryable() && !trial && pauseBeforeRetry()) {
            outcome = sendOnce(chunk);
        }
        if (outcome.success()) {
            circuit.recordSuccess();
            purgedUrls.increment(chunk.size());
            return true;
        }
        if (outcome.retryable()) {
            circuit.recordOutageFailure();
        }
        failedUrls.increment(chunk.size());
        // Summary after the retry; each failed attempt already logged its own ERROR (phase 441).
        log.warn("Cloudflare cache purge failed (urlCount={}, errorCode={}, urls=[omitted])",
                chunk.size(), outcome.errorCode());
        return false;
    }

    private void skipWhileOpen(PurgeCircuitBreaker circuit, int urlCount) {
        failedUrls.increment(urlCount);
        if (circuit.claimWarningForCurrentWindow()) {
            log.warn("Cloudflare cache purge circuit open after {} consecutive failures — skipping purges for up to "
                    + "{} s (urlCount={}, urls=[omitted])", PurgeCircuitBreaker.FAILURE_THRESHOLD,
                    PurgeCircuitBreaker.OPEN_DURATION.toSeconds(), urlCount);
        }
    }

    /**
     * One POST. The catch-all is deliberate: this runs after the DB commit on the blob-purge path, where an
     * escaping exception would only abort the caller's remaining cleanup — every failure is translated into an
     * {@link Outcome} (counted + logged by the caller), never swallowed silently.
     */
    private Outcome sendOnce(List<String> chunk) {
        try {
            return restClient.post()
                    .uri(PURGE_PATH, zoneId)
                    .header(HttpHeaders.AUTHORIZATION, bearerHeader)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(new PurgeRequest(chunk))
                    .exchange((request, response) -> classify(response.getStatusCode(), readBody(response)), true);
        } catch (RuntimeException ex) {
            boolean transport = BrevoRestClients.isTransportFailure(ex);
            // Phase 441: one ERROR per failed attempt. The URL carries only the zone id; the token is a header.
            failure().reason(ExternalCallFailure.transportReason(ex))
                    .detail(ExternalCallFailure.rootCauseName(ex)).log(log, ex);
            return new Outcome(false, transport, ex.getClass().getSimpleName());
        }
    }

    private static ExternalCallFailure failure() {
        return ExternalCallFailure.of(SERVICE, OP_PURGE);
    }

    /**
     * At most {@value #MAX_RESPONSE_BYTES} bytes are read, then parsed (audit-fix cycle 1: never an uncapped body).
     * A non-JSON error page (e.g. a 502 from an intermediary), an empty or an oversized (truncated) body yields
     * {@code null} — classified by status alone.
     */
    private static PurgeResponse readBody(ClientHttpResponse response) {
        try (InputStream body = response.getBody()) {
            byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES);
            return bytes.length == 0 ? null : RESPONSE_READER.readValue(bytes);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static Outcome classify(HttpStatusCode status, PurgeResponse body) {
        String code = errorCode(status, body);
        boolean retryable = status.value() == 429 || status.is5xxServerError();
        boolean success = !retryable && status.value() == 200 && body != null && body.success();
        if (!success) {
            // Phase 441: one ERROR per failed attempt, with Cloudflare's first error message as the detail.
            failure().http(status.value()).reason(body == null && status.value() == 200
                    ? ExternalCallFailure.UNREADABLE_RESPONSE : code).detail(errorMessage(body)).log(log);
        }
        return new Outcome(success, retryable, code);
    }

    private static String errorMessage(PurgeResponse body) {
        if (body == null || body.errors() == null || body.errors().isEmpty()) {
            return null;
        }
        return body.errors().get(0).message();
    }

    private static String errorCode(HttpStatusCode status, PurgeResponse body) {
        if (body != null && body.errors() != null && !body.errors().isEmpty()) {
            return String.valueOf(body.errors().get(0).code());
        }
        return "http_" + status.value();
    }

    /** @return {@code false} when interrupted (no retry; interrupt flag restored). */
    private boolean pauseBeforeRetry() {
        try {
            Thread.sleep(retryDelay);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void logMode(boolean r2Enabled) {
        if (enabled) {
            log.info("CloudflareCachePurger enabled — deleted media URLs are purged from the edge cache");
        } else if (r2Enabled) {
            log.error("CloudflareCachePurger disabled (app.cloudflare-cdn.zone-id / purge-token blank) while R2 is "
                    + "enabled — deleted media stays edge-cached up to 7 d");
        } else {
            log.info("CloudflareCachePurger disabled — no zone-id / purge-token configured");
        }
    }

    private record Outcome(boolean success, boolean retryable, String errorCode) {}

    record PurgeRequest(List<String> files) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PurgeResponse(boolean success, List<CloudflareError> errors) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record CloudflareError(int code, String message) {}
}
