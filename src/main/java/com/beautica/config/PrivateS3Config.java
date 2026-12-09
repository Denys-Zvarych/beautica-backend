package com.beautica.config;

import com.beautica.media.service.PrivateBlobStorage;
import com.beautica.media.service.PrivateR2StorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;

/**
 * Phase 622 (MED-66, D7) — wires the PRIVATE client-note bucket: its own {@link S3Client} and {@link S3Presigner}
 * (credentials from {@code app.cloudflare-r2-private.*}, account id / endpoint / timeouts reused from
 * {@code app.cloudflare-r2}, built through {@link S3Config#configure} so the checksum and timeout policy is the same).
 *
 * <p>The clients are NOT exposed as beans — a second {@code S3Client} bean would make the public
 * {@code R2StorageService}'s {@code Optional<S3Client>} ambiguous. Only the {@link PrivateBlobStorage} is a bean.
 * With {@code app.cloudflare-r2.enabled=false} (the default) it is the stub; with {@code true} a blank credential, a
 * blank bucket, or a private bucket or access key id equal to the public one fails boot on {@code prod}. Off prod
 * (local / staging / test) a missing private bucket or BOTH missing credentials never block boot (a half-set credential pair fails boot): it is the stub, one WARN is logged
 * and photo uploads answer 503 ({@code ClientNotePhotoStore#requireEnabled}).
 */
@Slf4j
@Configuration
public class PrivateS3Config {

    private static final Region R2_REGION = Region.of("auto");

    /** True on the real prod environment only ({@code prod} without {@code staging}); staging runs as {@code prod,staging}. */
    static final String PROD_PROFILE_EXPRESSION =
            "#{environment.acceptsProfiles(T(org.springframework.core.env.Profiles).of('prod & !staging'))}";

    @Bean(destroyMethod = "close")
    public PrivateBlobStorage privateBlobStorage(
            PrivateR2Properties properties,
            @Value("${app.cloudflare-r2.enabled:false}") boolean enabled,
            @Value("${app.cloudflare-r2.account-id:}") String accountId,
            @Value("${app.cloudflare-r2.endpoint:}") String endpointOverride,
            @Value("${app.cloudflare-r2.allow-custom-endpoint:false}") boolean allowCustomEndpoint,
            @Value("${app.cloudflare-r2.bucket:}") String publicBucket,
            @Value("${app.cloudflare-r2.access-key-id:}") String publicAccessKeyId,
            @Value("${app.cloudflare-r2.connection-timeout:5s}") String connectionTimeout,
            @Value("${app.cloudflare-r2.socket-timeout:30s}") String socketTimeout,
            @Value(PROD_PROFILE_EXPRESSION) boolean prodProfile) {
        if (!enabled) {
            return PrivateR2StorageService.disabled();
        }
        if (!prodProfile) {
            requireCredentialsAllOrNothing(properties);
        }
        if (!prodProfile && privateConfigurationIncomplete(properties)) {
            log.warn("Private R2 (client notes) is DISABLED: private bucket/credentials are not configured "
                    + "(missing: {}); photo uploads answer 503, text notes keep working",
                    missingProperties(properties));
            return PrivateR2StorageService.disabled();
        }
        requireConfigured("app.cloudflare-r2-private.bucket", properties.bucket());
        requireConfigured("app.cloudflare-r2-private.access-key-id", properties.accessKeyId());
        requireConfigured("app.cloudflare-r2-private.secret-access-key", properties.secretAccessKey());
        requireConfigured("app.cloudflare-r2.account-id", accountId);
        if (properties.bucket().equals(publicBucket)) {
            throw new IllegalStateException(
                    "app.cloudflare-r2-private.bucket must differ from app.cloudflare-r2.bucket — "
                            + "client-note photos never share the public bucket");
        }
        if (properties.accessKeyId().equals(publicAccessKeyId)) {
            throw new IllegalStateException(
                    "app.cloudflare-r2-private.access-key-id must differ from app.cloudflare-r2.access-key-id — "
                            + "one R2 token per bucket");
        }
        URI endpoint = S3Config.resolveEndpoint(accountId, endpointOverride, allowCustomEndpoint);
        S3Client client = S3Config.configure(S3Client.builder(), accountId, properties.accessKeyId(),
                        properties.secretAccessKey(), endpointOverride, allowCustomEndpoint,
                        OutboundTimeouts.requirePositive("app.cloudflare-r2.connection-timeout",
                                DurationStyle.detectAndParse(connectionTimeout)),
                        OutboundTimeouts.requirePositive("app.cloudflare-r2.socket-timeout",
                                DurationStyle.detectAndParse(socketTimeout)))
                .build();
        S3Presigner presigner = S3Presigner.builder()
                .endpointOverride(endpoint)
                .region(R2_REGION)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(properties.accessKeyId(), properties.secretAccessKey())))
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
                .build();
        log.info("Private R2 enabled: client-note photos use a separate bucket and token");
        return new PrivateR2StorageService(client, presigner, properties.bucket());
    }

    /**
     * Off prod, both credentials absent means private storage is intentionally off; exactly one set is a typo and fails
     * boot. Names the missing property only, never a value.
     */
    private static void requireCredentialsAllOrNothing(PrivateR2Properties properties) {
        boolean keyIdBlank = isBlank(properties.accessKeyId());
        boolean secretBlank = isBlank(properties.secretAccessKey());
        if (keyIdBlank != secretBlank) {
            throw new IllegalStateException("Private R2 is half-configured: "
                    + (keyIdBlank ? "app.cloudflare-r2-private.access-key-id" : "app.cloudflare-r2-private.secret-access-key")
                    + " is not configured while the other credential is set — set both or neither");
        }
    }

    private static boolean privateConfigurationIncomplete(PrivateR2Properties properties) {
        return !missingProperties(properties).isEmpty();
    }

    /** Property NAMES only, never values. */
    private static java.util.List<String> missingProperties(PrivateR2Properties properties) {
        java.util.List<String> missing = new java.util.ArrayList<>();
        if (isBlank(properties.bucket())) {
            missing.add("app.cloudflare-r2-private.bucket");
        }
        if (isBlank(properties.accessKeyId())) {
            missing.add("app.cloudflare-r2-private.access-key-id");
        }
        if (isBlank(properties.secretAccessKey())) {
            missing.add("app.cloudflare-r2-private.secret-access-key");
        }
        return missing;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static void requireConfigured(String propertyName, String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(
                    "Cloudflare R2 is enabled (app.cloudflare-r2.enabled=true) but " + propertyName
                            + " is not configured");
        }
    }
}
