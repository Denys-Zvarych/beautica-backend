package com.beautica.auth.social.apple;

/** B674 — an Apple HTTP call failed. Carries only a normalised reason token and the status: never a body or a token. */
public class AppleCallException extends RuntimeException {

    private final String reason;
    private final Integer http;

    public AppleCallException(String reason, Integer http) {
        super(reason, null, false, false);
        this.reason = reason;
        this.http = http;
    }

    public String reason() {
        return reason;
    }

    /** The HTTP status, or null for a transport failure. */
    public Integer http() {
        return http;
    }
}
