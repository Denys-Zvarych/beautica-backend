package com.beautica.contract;

import org.springframework.http.ResponseEntity;

import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Phase 703 — every response header as one sorted text block, for golden comparison. Transport headers, which belong
 * to the container and the connection, are left out; values that differ on every run are replaced by a marker.
 */
final class WireHeaders {

    private static final Set<String> TRANSPORT =
            Set.of("date", "content-length", "transfer-encoding", "connection", "keep-alive");

    private WireHeaders() {
    }

    static String of(ResponseEntity<?> response) {
        String headers = response.getHeaders().headerSet().stream()
                .map(e -> e.getKey().toLowerCase(Locale.ROOT) + ": " + String.join(" | ", e.getValue()))
                .filter(line -> !TRANSPORT.contains(line.substring(0, line.indexOf(':'))))
                .map(WireHeaders::mask)
                .sorted()
                .collect(Collectors.joining("\n"));
        return "HTTP " + response.getStatusCode().value() + "\n" + headers;
    }

    private static String mask(String line) {
        if (line.startsWith("x-request-id: ")) {
            return "x-request-id: <request-id>";
        }
        // Seconds left in the bucket window, so it may read one less; anything outside the window stays visible.
        if (line.matches("retry-after: ([1-9]|[1-9][0-9]|[1-8][0-9]{2}|900)")) {
            return "retry-after: <1..900>";
        }
        return line.replaceAll("^etag: (W/)?\"[0-9a-f]+\"$", "etag: $1\"<hash>\"");
    }
}
