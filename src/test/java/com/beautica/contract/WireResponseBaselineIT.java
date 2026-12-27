package com.beautica.contract;

import com.beautica.review.repository.ReviewRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.transaction.support.TransactionTemplate;

@DisplayName("Phase 702 — success bodies are frozen as wire text before the Boot upgrades")
class WireResponseBaselineIT extends AbstractWireContractIT {

    @Autowired
    private ReviewRepository reviewRepository;

    @Autowired
    private TransactionTemplate transactionTemplate;

    @Test
    @DisplayName("login and profile bodies are kept when read")
    void should_keepLoginAndProfileBodies_when_read() throws Exception {
        WireSeed seed = seed();
        WireSeed.Graph graph = seed.salonGraph();

        seed.review(graph);
        transactionTemplate.executeWithoutResult(status -> {
            reviewRepository.recalculateMasterRating(graph.masterId());
            reviewRepository.recalculateSalonRating(graph.salonId());
        });
        seed.legacyWorkingHours(graph.masterId());

        assertWire("response-login", call(HttpMethod.POST, "/api/v1/auth/login", json(),
                "{\"email\":\"" + WireSeed.CLIENT_EMAIL + "\",\"password\":\"Str0ngP@ss1!\"}"));
        assertWire("response-users-me", get("/api/v1/users/me", seed.token(WireSeed.CLIENT_EMAIL)));
        assertWire("response-master-profile", get("/api/v1/masters/" + graph.masterId(), null));
        assertWire("response-salon-profile", get("/api/v1/salons/" + graph.salonId(), null));
    }

    @Test
    @DisplayName("booking bodies are kept when read")
    void should_keepBookingBodies_when_read() throws Exception {
        WireSeed seed = seed();
        WireSeed.Graph graph = seed.salonGraph();
        String client = seed.token(WireSeed.CLIENT_EMAIL);

        assertWire("response-booking-details", get("/api/v1/bookings/" + graph.nextBooking(), client));
        assertWire("response-booking-list-page-1", get("/api/v1/bookings/me?page=0&size=2", client));
        assertWire("response-booking-list-page-2", get("/api/v1/bookings/me?page=1&size=2", client));
        assertWire("response-booked-days",
                get("/api/v1/bookings/me/booked-days?from=2035-02-01&to=2035-03-31", client));
        assertWire("response-free-slots", get("/api/v1/masters/" + graph.masterId()
                + "/slots?date=2035-03-12&serviceId=" + graph.serviceId(), client));
    }

    @Test
    @DisplayName("dashboard, search and notification bodies are kept when read")
    void should_keepDashboardSearchAndNotificationBodies_when_read() throws Exception {
        WireSeed seed = seed();
        WireSeed.Graph graph = seed.salonGraph();
        seed.notifications(graph.clientId(), graph.nextBooking(), graph.pastBooking());
        seed.soloService(seed.soloMaster());

        assertWire("response-dashboard-revenue",
                get("/api/v1/dashboard/revenue?from=2035-02-01&to=2035-03-31", seed.token(WireSeed.OWNER_EMAIL)));
        assertWire("response-search-masters", get("/api/v1/search/masters?page=0&size=20", null));
        assertWire("response-search-salons", get("/api/v1/search/salons?page=0&size=20", null));
        assertWire("response-notifications",
                get("/api/v1/notifications?page=0&size=20", seed.token(WireSeed.CLIENT_EMAIL)));
    }
}
