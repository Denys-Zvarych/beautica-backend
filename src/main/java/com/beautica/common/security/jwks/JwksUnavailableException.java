package com.beautica.common.security.jwks;

/** No key set could be fetched and nothing usable is cached (cold cache, or the stale window ran out). */
public class JwksUnavailableException extends RuntimeException {

    public JwksUnavailableException(String reason) {
        super(reason, null, false, false);
    }
}
