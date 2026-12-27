package com.beautica.config;

import com.beautica.auth.filter.ClientIpDiagnosticFilter;
import com.beautica.auth.filter.ClientIpResolver;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bucket;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.regex.Pattern;

/**
 * TEMPORARY (phase B524, removed by phase 525). Registers the client-IP diagnostic on staging only, switched on only
 * by a well-formed run code in {@code APP_RATE_LIMIT_DEBUG_CLIENT_IP}.
 */
@Configuration
@ConditionalOnProperty(name = "beautica.environment", havingValue = "staging")
public class ClientIpDiagnosticConfig {

    /** After RequestIdFilter, before Spring Security, so a 429 is logged too. */
    static final int ORDER = Ordered.HIGHEST_PRECEDENCE + 12;

    private static final Pattern RUN_CODE = Pattern.compile("[a-z0-9]{12,16}");

    @Bean
    FilterRegistrationBean<ClientIpDiagnosticFilter> clientIpDiagnosticRegistration(
            @Value("${app.rate-limit.debug-client-ip:}") String runCode,
            @Value("${app.rate-limit.catalogue-browse-capacity:60}") long capacity,
            @Value("${RAILWAY_REPLICA_ID:}") String replicaId,
            ClientIpResolver resolver,
            ClientIpProperties properties,
            @Qualifier("catalogueBrowseBuckets") LoadingCache<String, Bucket> buckets) {
        var registration = new FilterRegistrationBean<>(
                new ClientIpDiagnosticFilter(runCode, resolver, properties, buckets, capacity, replicaId));
        registration.addUrlPatterns("/api/v1/app/config");
        registration.setOrder(ORDER);
        registration.setEnabled(RUN_CODE.matcher(runCode).matches());
        return registration;
    }
}
