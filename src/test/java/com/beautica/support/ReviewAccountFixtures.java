package com.beautica.support;

import com.beautica.booking.BookingTestFixtures;
import com.beautica.common.security.ReviewAccountRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

/**
 * B590 — shared seeding for the review-account hiding ITs: real and review providers (independent master, salon with one
 * salon master), flagged / unflagged client tokens, the operator flag exactly as prod sets it (raw SQL), the registry
 * refresh the hiding reads, and the byte-comparable error body. Providers are bookable (service + weekly hours) and each
 * carries a booking slug, so search, profile, slot and link assertions all see a live provider.
 */
public final class ReviewAccountFixtures {

    /** A bookable independent master with a booking link. */
    public record IndependentMaster(UUID masterId, UUID serviceId, String email, String slug) {
    }

    /** A bookable salon with one salon master and a salon booking link. */
    public record SalonProvider(UUID salonId, UUID masterId, UUID serviceId, String ownerEmail, String masterEmail,
                                String slug) {
    }

    private final BookingTestFixtures fx;
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final ReviewAccountRegistry registry;

    public ReviewAccountFixtures(BookingTestFixtures fx, JdbcTemplate jdbc, ObjectMapper objectMapper,
                                 ReviewAccountRegistry registry) {
        this.fx = fx;
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
        this.registry = registry;
    }

    public IndependentMaster independentMaster(boolean review) {
        String email = fx.reviewTestEmail("master");
        UUID masterId = fx.createIndependentMaster(email);
        fx.nameMaster(masterId);
        UUID serviceId = fx.createIndependentMasterService(masterId);
        fx.addWorkingHoursForEveryDay(masterId);
        String slug = "b590-m-" + Long.toString(System.nanoTime(), 36);
        jdbc.update("UPDATE masters SET booking_slug = ? WHERE id = ?", slug, masterId);
        if (review) {
            fx.flagMasterUser(masterId);
        }
        return new IndependentMaster(masterId, serviceId, email, slug);
    }

    /** {@code review} flags the salon OWNER, so the salon and its masters are review providers (D3). */
    public SalonProvider salon(boolean review) {
        BookingTestFixtures.SalonFixture salon = fx.createSalon(fx.reviewTestEmail("owner"));
        fx.nameMaster(salon.masterId());
        UUID serviceId = fx.createSalonService(salon.salonId(), salon.masterId());
        fx.addWorkingHoursForEveryDay(salon.masterId());
        String slug = "b590-s-" + Long.toString(System.nanoTime(), 36);
        jdbc.update("UPDATE salons SET booking_slug = ?, name = ? WHERE id = ?", slug, "Salon " + slug, salon.salonId());
        if (review) {
            fx.flagReviewAccount(userId(salon.ownerEmail()));
        }
        return new SalonProvider(salon.salonId(), salon.masterId(), serviceId, salon.ownerEmail(), salon.masterEmail(), slug);
    }

    /** A CLIENT account (flagged when {@code review}); returns its bearer token. */
    public String clientToken(boolean review) throws Exception {
        String email = fx.reviewTestEmail("client");
        UUID id = fx.createUser(email, "CLIENT", null);
        if (review) {
            fx.flagReviewAccount(id);
        }
        return fx.tokenFor(email);
    }

    public UUID userId(String email) {
        return jdbc.queryForObject("SELECT id FROM users WHERE email = ?", UUID.class, email);
    }

    /** Publishes the flags just written to the in-memory sets the hiding reads (the operator flag is a raw SQL write). */
    public void publishFlags() {
        registry.refresh();
    }

    /** Clears every flag and the sets (test hygiene: the registry is shared by every IT in the JVM). */
    public void clearFlags() {
        jdbc.update("UPDATE users SET is_review_account = false WHERE is_review_account");
        registry.refresh();
    }

    /** Body minus its volatile timestamp / requestId, so two 404s compare byte for byte otherwise. */
    public String body(ResponseEntity<String> response) throws Exception {
        JsonNode node = objectMapper.readTree(response.getBody());
        strip(node);
        return objectMapper.writeValueAsString(node);
    }

    private void strip(JsonNode node) {
        if (node instanceof ObjectNode obj) {
            obj.remove("timestamp");
            obj.remove("requestId");
            obj.elements().forEachRemaining(this::strip);
        }
    }
}
