package com.beautica.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Phase 622 (MED-66) — the PRIVATE client-note bucket, bound from {@code app.cloudflare-r2-private.*}. Account id,
 * endpoint and timeouts are shared with {@code app.cloudflare-r2} ({@link PrivateS3Config}); the credentials are a
 * token scoped to this bucket only. Blank credentials fail boot when {@code R2_ENABLED=true}.
 */
@ConfigurationProperties(prefix = "app.cloudflare-r2-private")
public record PrivateR2Properties(String bucket, String accessKeyId, String secretAccessKey) {

    /** Never print the credentials (actuator configprops, debug logs, heap dumps). */
    @Override
    public String toString() {
        return "PrivateR2Properties{bucket=" + bucket + ", accessKeyId=[REDACTED], secretAccessKey=[REDACTED]}";
    }
}
