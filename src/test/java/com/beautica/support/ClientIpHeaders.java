package com.beautica.support;

import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * The headers a test sends to choose its own per-IP bucket (AUTH-D21, phase 525): {@code X-Real-IP} is the key,
 * {@code X-Forwarded-For} is never read.
 */
public final class ClientIpHeaders {

    public static final String CLIENT_IP = "X-Real-IP";
    private static final String FORWARDED_FOR = "X-Forwarded-For";

    private ClientIpHeaders() {
    }

    public static void set(HttpHeaders headers, String clientIp) {
        headers.set(CLIENT_IP, clientIp);
    }

    public static void set(MockHttpServletRequest request, String clientIp) {
        request.removeHeader(CLIENT_IP);
        request.addHeader(CLIENT_IP, clientIp);
    }

    /** A client behind a Railway hop, the shape measured on staging: only the client may decide the key. */
    public static void behindHop(HttpHeaders headers, String clientIp, String hopIp) {
        headers.set(CLIENT_IP, clientIp);
        headers.set(FORWARDED_FOR, clientIp + ", " + hopIp);
    }
}
