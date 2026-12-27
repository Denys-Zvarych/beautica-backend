package com.beautica.auth.filter;

import com.beautica.common.security.BearerTokenExtractor;
import com.beautica.config.ClientIpProperties;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * TEMPORARY staging-only diagnostic (phase B524), removed by phase 525. Logs, masked, which request field carries
 * the client address behind Railway. It only reads: it never changes the request or the response, never creates a
 * bucket or takes a token, and no raw header value, run code, token or exception message reaches the log.
 * Registered by {@code ClientIpDiagnosticConfig}; not a {@code @Component}.
 */
@Slf4j
public class ClientIpDiagnosticFilter extends OncePerRequestFilter {

    static final int MAX_LINES = 300;

    private static final Pattern EDGE = Pattern.compile("[A-Za-z0-9/_-]{1,40}");
    private static final Pattern HEADER_NAME = Pattern.compile("[a-z0-9-]{1,40}");
    private static final Pattern REPLICA = Pattern.compile("[A-Za-z0-9-]{1,8}");
    private static final Set<String> NAMED_HEADERS = Set.of("x-forwarded-for", "x-real-ip",
            "x-envoy-external-address", "cf-connecting-ip", "true-client-ip", "fastly-client-ip", "forwarded");
    private static final int MAX_XFF_SHOWN_PER_END = 4;
    private static final int MAX_HEADER_LINES = 3;
    private static final int MAX_OTHER = 5;

    private final Pattern diagQuery;
    private final ClientIpResolver resolver;
    private final ClientIpProperties properties;
    private final LoadingCache<String, Bucket> buckets;
    private final long capacity;
    private final String replica;
    private final String boot = randomHex(3);
    private final MaskedIp masked = new MaskedIp();
    private final AtomicInteger lines = new AtomicInteger();

    public ClientIpDiagnosticFilter(String runCode, ClientIpResolver resolver, ClientIpProperties properties,
            LoadingCache<String, Bucket> buckets, long capacity, String replicaId) {
        this.diagQuery = Pattern.compile("diag=" + Pattern.quote(runCode) + "-([a-z0-9]{1,16})");
        this.resolver = resolver;
        this.properties = properties;
        this.buckets = buckets;
        this.capacity = capacity;
        this.replica = shortReplica(replicaId);
    }

    @Override
    protected void initFilterBean() {
        log.info("CLIENT_IP_DIAG on");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String tag = acceptedTag(request);
        int n = tag == null ? 0 : claimLine();
        if (n == 0) {
            chain.doFilter(request, response);
            return;
        }
        boolean threw = true;
        try {
            chain.doFilter(request, response);
            threw = false;
        } finally {
            writeLine(n, tag, request, response, threw);
        }
    }

    /**
     * The tester's tag, or {@code null} for every request that is not one of ours. Reads only the raw query string:
     * {@code getParameter} would make Tomcat parse a multipart body ahead of the rate limiter.
     */
    private String acceptedTag(HttpServletRequest request) {
        try {
            if (!"GET".equals(request.getMethod())) {
                return null;
            }
            String query = request.getQueryString();
            if (query == null) {
                return null;
            }
            Matcher m = diagQuery.matcher(query);
            return m.matches() ? m.group(1) : null;
        } catch (RuntimeException e) {
            logError(e);
            return null;
        }
    }

    /** The line number, or 0 once the cap is spent (the first refusal writes the stop line). */
    private int claimLine() {
        int n = lines.incrementAndGet();
        if (n <= MAX_LINES) {
            return n;
        }
        if (n == MAX_LINES + 1) {
            log.info("CLIENT_IP_DIAG stopped after {} lines, redeploy to reset", MAX_LINES);
        }
        return 0;
    }

    private void writeLine(int n, String tag, HttpServletRequest request, HttpServletResponse response,
            boolean threw) {
        try {
            String status = threw ? "threw" : Integer.toString(response.getStatus());
            log.info("CLIENT_IP_DIAG n={} tag={} status={} {}", n, tag, status, describe(request));
        } catch (RuntimeException e) {
            logError(e);
        }
    }

    private static void logError(RuntimeException e) {
        log.info("CLIENT_IP_DIAG error={}", e.getClass().getSimpleName());
    }

    private String describe(HttpServletRequest request) {
        String used = resolver.resolve(request);
        Bucket bucket = buckets.policy().getIfPresentQuietly(used);
        List<String> xffLines = headerLines(request, "X-Forwarded-For");
        return new StringJoiner(" ")
                .add("bearer=" + yesNo(BearerTokenExtractor.extract(request) != null))
                .add("trust=" + properties.trustForwardedHeaders())
                .add("cap=" + capacity)
                .add("left=" + (bucket == null ? "none" : Long.toString(bucket.getAvailableTokens())))
                .add("keys=" + buckets.estimatedSize())
                .add("replica=" + replica)
                .add("boot=" + boot)
                .add("peer=" + masked.render(request.getRemoteAddr()))
                .add("used=" + masked.render(used))
                .add("xffLines=" + xffLines.size())
                .add("xff=" + forwardedEntries(xffLines))
                .add("real=" + header(request, "X-Real-IP"))
                .add("envoy=" + header(request, "X-Envoy-External-Address"))
                .add("cf=" + header(request, "CF-Connecting-IP"))
                .add("trueClient=" + header(request, "True-Client-IP"))
                .add("fastly=" + header(request, "Fastly-Client-IP"))
                .add("forwarded=" + yesNo(request.getHeader("Forwarded") != null))
                .add("other=" + otherAddressHeaders(request))
                .add("edge=" + edge(request.getHeader("X-Railway-Edge")))
                .toString();
    }

    /** {@code <total>[entries]}, left to right; more than 8 show the first 4 and the last 4. */
    private String forwardedEntries(List<String> xffLines) {
        if (xffLines.isEmpty()) {
            return "0[]";
        }
        String[] parts = String.join(",", xffLines).split(",", -1);
        List<String> shown = new ArrayList<>();
        for (int i = 0; i < parts.length; i++) {
            boolean middle = parts.length > 2 * MAX_XFF_SHOWN_PER_END
                    && i >= MAX_XFF_SHOWN_PER_END && i < parts.length - MAX_XFF_SHOWN_PER_END;
            if (!middle) {
                shown.add(masked.render(parts[i].trim()));
            } else if (i == MAX_XFF_SHOWN_PER_END) {
                shown.add("...");
            }
        }
        return parts.length + "[" + String.join(",", shown) + "]";
    }

    private String header(HttpServletRequest request, String name) {
        List<String> values = headerLines(request, name);
        if (values.isEmpty()) {
            return "-";
        }
        String shown = values.stream().limit(MAX_HEADER_LINES).map(masked::render).collect(Collectors.joining("|"));
        return values.size() > MAX_HEADER_LINES ? shown + "+" + (values.size() - MAX_HEADER_LINES) : shown;
    }

    /** Other headers whose whole value is an address, {@code x-railway-*} first. */
    private String otherAddressHeaders(HttpServletRequest request) {
        return Collections.list(request.getHeaderNames()).stream()
                .map(name -> name.toLowerCase(Locale.ROOT))
                .distinct()
                .filter(name -> HEADER_NAME.matcher(name).matches() && !NAMED_HEADERS.contains(name))
                .filter(name -> masked.isAddress(request.getHeader(name)))
                .sorted(Comparator.comparing((String name) -> !name.startsWith("x-railway-")))
                .limit(MAX_OTHER)
                .map(name -> name + ":" + masked.render(request.getHeader(name)))
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static List<String> headerLines(HttpServletRequest request, String name) {
        Enumeration<String> values = request.getHeaders(name);
        return values == null ? List.of() : Collections.list(values);
    }

    private static String edge(String value) {
        if (value == null) {
            return "-";
        }
        return EDGE.matcher(value).matches() ? value : "bad(" + value.length() + ")";
    }

    private static String shortReplica(String replicaId) {
        String head = replicaId.substring(0, Math.min(8, replicaId.length()));
        return REPLICA.matcher(head).matches() ? head : "-";
    }

    private static String yesNo(boolean value) {
        return value ? "yes" : "no";
    }

    private static String randomHex(int bytes) {
        byte[] value = new byte[bytes];
        new SecureRandom().nextBytes(value);
        return HexFormat.of().formatHex(value);
    }
}
