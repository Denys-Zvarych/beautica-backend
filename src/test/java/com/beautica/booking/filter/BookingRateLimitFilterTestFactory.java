package com.beautica.booking.filter;

import tools.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.BandwidthBuilder;
import io.github.bucket4j.Bucket;

import java.time.Duration;
import java.util.EnumMap;
import java.util.Map;

/**
 * Single test fixture for building {@link BookingRateLimitFilter} through its one real constructor.
 * Every bucket slot defaults to a generous cache; a test overrides only the slot(s) it exercises, so
 * adding a slot to the production constructor touches this class and nowhere else.
 */
public final class BookingRateLimitFilterTestFactory {

    private static final long GENEROUS_CAPACITY = 100_000;

    /** One entry per constructor bucket parameter, in declaration order. */
    public enum Slot {
        WRITE, DECLINE, SCHEDULE_OVERRIDE, STAFF_SMS, SELF_DELETE, SALON_MASTER_SERVICES_READ,
        SALON_BOARD_READ, NOTIFICATION_FEED, CATALOGUE_BROWSE_PRINCIPAL, CATALOGUE_BROWSE,
        CATALOGUE_BROWSE_AUTHENTICATED_IP, BOOKING_LINK_MUTATION, PROVIDER_CLIENT_READ, FAVORITES_READ,
        PORTFOLIO_UPLOAD, CLIENT_NOTE_WRITE, IDENTITY_WRITE, ACCOUNT_TELEGRAM_LINK, ACCOUNT_TELEGRAM_SWITCH_OFF,
        ACCOUNT_TELEGRAM_READ
    }

    private static final com.beautica.auth.filter.ClientIpResolver CLIENT_IPS =
            new com.beautica.auth.filter.ClientIpResolver(com.beautica.config.ClientIpProperties.trustingForwardedHeaders());

    private BookingRateLimitFilterTestFactory() {
    }

    public static Builder builder() {
        return new Builder();
    }

    /** A fresh, effectively unlimited per-key bucket cache. */
    public static LoadingCache<String, Bucket> generousBuckets() {
        Bandwidth bandwidth = BandwidthBuilder.builder()
                .capacity(GENEROUS_CAPACITY)
                .refillIntervally(GENEROUS_CAPACITY, Duration.ofMinutes(1))
                .build();
        return Caffeine.newBuilder().build(key -> Bucket.builder().addLimit(bandwidth).build());
    }

    public static final class Builder {

        private final Map<Slot, LoadingCache<String, Bucket>> overrides = new EnumMap<>(Slot.class);

        private com.beautica.auth.filter.RateLimitRefusals refusals;

        public Builder refusals(com.beautica.auth.filter.RateLimitRefusals refusals) {
            this.refusals = refusals;
            return this;
        }

        public Builder with(Slot slot, LoadingCache<String, Bucket> buckets) {
            overrides.put(slot, buckets);
            return this;
        }

        /** Every slot uses the SAME cache instance (e.g. a mock) unless overridden afterwards. */
        public Builder withAll(LoadingCache<String, Bucket> buckets) {
            for (Slot slot : Slot.values()) {
                overrides.put(slot, buckets);
            }
            return this;
        }

        public BookingRateLimitFilter build(ObjectMapper objectMapper) {
            return new BookingRateLimitFilter(
                    slot(Slot.WRITE), slot(Slot.DECLINE), slot(Slot.SCHEDULE_OVERRIDE), slot(Slot.STAFF_SMS),
                    slot(Slot.SELF_DELETE), slot(Slot.SALON_MASTER_SERVICES_READ), slot(Slot.SALON_BOARD_READ),
                    slot(Slot.NOTIFICATION_FEED), slot(Slot.CATALOGUE_BROWSE_PRINCIPAL), slot(Slot.CATALOGUE_BROWSE),
                    slot(Slot.CATALOGUE_BROWSE_AUTHENTICATED_IP), slot(Slot.BOOKING_LINK_MUTATION),
                    slot(Slot.PROVIDER_CLIENT_READ), slot(Slot.FAVORITES_READ), slot(Slot.PORTFOLIO_UPLOAD),
                    slot(Slot.CLIENT_NOTE_WRITE), slot(Slot.IDENTITY_WRITE), slot(Slot.ACCOUNT_TELEGRAM_LINK),
                    slot(Slot.ACCOUNT_TELEGRAM_SWITCH_OFF), slot(Slot.ACCOUNT_TELEGRAM_READ), CLIENT_IPS, objectMapper, refusals);
        }

        /** Same buckets, but the filter is a pass-through that never throttles (for security-matcher wiring tests). */
        public BookingRateLimitFilter buildPassThrough(ObjectMapper objectMapper) {
            return new BookingRateLimitFilter(
                    slot(Slot.WRITE), slot(Slot.DECLINE), slot(Slot.SCHEDULE_OVERRIDE), slot(Slot.STAFF_SMS),
                    slot(Slot.SELF_DELETE), slot(Slot.SALON_MASTER_SERVICES_READ), slot(Slot.SALON_BOARD_READ),
                    slot(Slot.NOTIFICATION_FEED), slot(Slot.CATALOGUE_BROWSE_PRINCIPAL), slot(Slot.CATALOGUE_BROWSE),
                    slot(Slot.CATALOGUE_BROWSE_AUTHENTICATED_IP), slot(Slot.BOOKING_LINK_MUTATION),
                    slot(Slot.PROVIDER_CLIENT_READ), slot(Slot.FAVORITES_READ), slot(Slot.PORTFOLIO_UPLOAD),
                    slot(Slot.CLIENT_NOTE_WRITE), slot(Slot.IDENTITY_WRITE), slot(Slot.ACCOUNT_TELEGRAM_LINK),
                    slot(Slot.ACCOUNT_TELEGRAM_SWITCH_OFF), slot(Slot.ACCOUNT_TELEGRAM_READ), CLIENT_IPS, objectMapper) {
                @Override
                protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest req,
                                                jakarta.servlet.http.HttpServletResponse res,
                                                jakarta.servlet.FilterChain chain)
                        throws jakarta.servlet.ServletException, java.io.IOException {
                    chain.doFilter(req, res);
                }

                @Override
                public boolean shouldNotFilter(jakarta.servlet.http.HttpServletRequest request) {
                    return true;
                }
            };
        }

        private LoadingCache<String, Bucket> slot(Slot slot) {
            LoadingCache<String, Bucket> buckets = overrides.get(slot);
            return buckets != null ? buckets : generousBuckets();
        }
    }
}
