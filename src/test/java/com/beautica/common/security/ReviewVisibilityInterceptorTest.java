package com.beautica.common.security;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerMapping;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ReviewVisibilityInterceptor — unit")
class ReviewVisibilityInterceptorTest {

    private static final UUID REVIEW_USER = UUID.randomUUID();
    private static final UUID REVIEW_MASTER = UUID.randomUUID();
    private static final UUID REVIEW_SALON = UUID.randomUUID();
    private static final UUID REAL_MASTER = UUID.randomUUID();
    private static final UUID REAL_SALON = UUID.randomUUID();
    private static final String NIL = new UUID(0L, 0L).toString();
    private static final String DEAD_SLUG = ReviewVisibilityInterceptor.UNKNOWN_SLUG;

    private final ReviewAccountSnapshotRepository repository = mock(ReviewAccountSnapshotRepository.class);
    private ReviewAccountRegistry registry;
    private ReviewVisibilityInterceptor interceptor;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        registry = new ReviewAccountRegistry(repository, new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), java.time.Clock.systemUTC());
        interceptor = new ReviewVisibilityInterceptor(registry, new ReviewViewerSide(registry));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private void flagged() {
        when(repository.load()).thenReturn(new ReviewAccountRegistry.Snapshot(
                Set.of(REVIEW_USER), Set.of(REVIEW_MASTER), Set.of(REVIEW_SALON),
                Set.of("review-master"), Set.of("review-salon")));
        registry.refresh();
    }

    private static void signInAs(UUID userId) {
        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(
                "u", null, AuthorityUtils.createAuthorityList("ROLE_CLIENT"));
        token.setDetails(userId);
        SecurityContextHolder.getContext().setAuthentication(token);
    }

    /** Runs the interceptor for a handler that matched {@code pattern} with {@code vars}; returns the vars the handler sees. */
    private Map<String, String> vars(String method, String pattern, Map<String, String> vars) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, pattern);
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, pattern);
        request.setAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE, vars);
        boolean proceed = interceptor.preHandle(request, new MockHttpServletResponse(), new Object());
        assertThat(proceed).isTrue();
        @SuppressWarnings("unchecked")
        Map<String, String> seen = (Map<String, String>) request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
        return seen;
    }

    @Test
    @DisplayName("nothing flagged: every route passes untouched (same map instance), whoever asks")
    void should_changeNothing_when_nothingFlagged() {
        signInAs(UUID.randomUUID());
        Map<String, String> in = Map.of("masterId", REAL_MASTER.toString());

        assertThat(vars("GET", "/api/v1/masters/{masterId}", in)).isSameAs(in);
    }

    @Test
    @DisplayName("anonymous / real viewer: a review master id becomes the unknown id, a real master id is untouched")
    void should_hideReviewMasterId_when_realViewer() {
        flagged();

        assertThat(vars("GET", "/api/v1/masters/{masterId}", Map.of("masterId", REVIEW_MASTER.toString())))
                .containsEntry("masterId", NIL);
        assertThat(vars("GET", "/api/v1/masters/{masterId}/slots", Map.of("masterId", REVIEW_MASTER.toString())))
                .containsEntry("masterId", NIL);
        assertThat(vars("GET", "/api/v1/masters/{masterId}/working-days", Map.of("masterId", REVIEW_MASTER.toString())))
                .containsEntry("masterId", NIL);
        assertThat(vars("GET", "/api/v1/masters/{masterId}", Map.of("masterId", REAL_MASTER.toString())))
                .containsEntry("masterId", REAL_MASTER.toString());
    }

    @Test
    @DisplayName("review viewer: a real master id is hidden, the review master's own id is visible")
    void should_hideRealMasterId_when_reviewViewer() {
        flagged();
        signInAs(REVIEW_USER);

        assertThat(vars("GET", "/api/v1/masters/{masterId}", Map.of("masterId", REAL_MASTER.toString())))
                .containsEntry("masterId", NIL);
        assertThat(vars("GET", "/api/v1/masters/{masterId}", Map.of("masterId", REVIEW_MASTER.toString())))
                .containsEntry("masterId", REVIEW_MASTER.toString());
    }

    @Test
    @DisplayName("salon profile: review salon hidden from a real viewer, real salon hidden from a review viewer")
    void should_hideSalonId_when_otherSide() {
        flagged();

        assertThat(vars("GET", "/api/v1/salons/{salonId}", Map.of("salonId", REVIEW_SALON.toString())))
                .containsEntry("salonId", NIL);
        signInAs(REVIEW_USER);
        assertThat(vars("GET", "/api/v1/salons/{salonId}", Map.of("salonId", REAL_SALON.toString())))
                .containsEntry("salonId", NIL);
        assertThat(vars("GET", "/api/v1/salons/{salonId}", Map.of("salonId", REVIEW_SALON.toString())))
                .containsEntry("salonId", REVIEW_SALON.toString());
    }

    @Test
    @DisplayName("booking links of a review provider are dead for EVERYONE, a review viewer included")
    void should_killReviewLinks_when_anyViewer() {
        flagged();
        signInAs(REVIEW_USER);

        assertThat(vars("GET", "/api/v1/book/{slug}/info", Map.of("slug", "review-master"))).containsEntry("slug", DEAD_SLUG);
        assertThat(vars("POST", "/api/v1/book/{slug}/booking", Map.of("slug", "review-master"))).containsEntry("slug", DEAD_SLUG);
        assertThat(vars("GET", "/api/v1/book/s/{slug}/info", Map.of("slug", "review-salon"))).containsEntry("slug", DEAD_SLUG);
        Map<String, String> salonMaster = vars("POST", "/api/v1/book/s/{slug}/masters/{masterId}/booking",
                Map.of("slug", "real-salon", "masterId", REVIEW_MASTER.toString()));
        assertThat(salonMaster).containsEntry("slug", DEAD_SLUG).containsEntry("masterId", NIL);
        assertThat(vars("GET", "/api/v1/book/s/{slug}/masters/{masterId}/availability",
                Map.of("slug", "review-salon", "masterId", REAL_MASTER.toString())))
                .containsEntry("slug", DEAD_SLUG);
    }

    @Test
    @DisplayName("real links, other methods on the same pattern, other routes and non-UUID ids are left alone")
    void should_leaveOtherRoutesAlone_when_flagged() {
        flagged();
        Map<String, String> real = Map.of("slug", "real-master");
        Map<String, String> flaggedId = Map.of("masterId", REVIEW_MASTER.toString());

        assertThat(vars("GET", "/api/v1/book/{slug}/info", real)).isSameAs(real);
        assertThat(vars("DELETE", "/api/v1/masters/{masterId}", flaggedId)).isSameAs(flaggedId);
        assertThat(vars("GET", "/api/v1/masters/me", Map.of())).isEmpty();
        assertThat(vars("POST", "/api/v1/masters/{masterId}/overrides", flaggedId)).isSameAs(flaggedId);
        assertThat(vars("GET", "/api/v1/clients/{masterId}", flaggedId)).isSameAs(flaggedId);
        assertThat(vars("GET", "/api/v1/masters/{masterId}", Map.of("masterId", "not-a-uuid")))
                .containsEntry("masterId", "not-a-uuid");
    }

    @Test
    @DisplayName("HEAD is treated exactly like GET on profiles and on the generic masterId / salonId reads")
    void should_hideOnHead_exactlyLikeGet() {
        flagged();

        assertThat(vars("HEAD", "/api/v1/masters/{masterId}", Map.of("masterId", REVIEW_MASTER.toString())))
                .containsEntry("masterId", NIL);
        assertThat(vars("HEAD", "/api/v1/salons/{salonId}", Map.of("salonId", REVIEW_SALON.toString())))
                .containsEntry("salonId", NIL);
        assertThat(vars("HEAD", "/api/v1/book/{slug}/info", Map.of("slug", "review-master")))
                .containsEntry("slug", DEAD_SLUG);
    }

    @Test
    @DisplayName("every public masters/salons read carrying {masterId}/{salonId} is hidden, not a hand-picked list")
    void should_hideEveryPublicReadCarryingAnId() {
        flagged();
        List<String> masterPatterns = List.of(
                "/api/v1/masters/{masterId}/services", "/api/v1/masters/{masterId}/reviews",
                "/api/v1/masters/{masterId}/reviews/summary", "/api/v1/masters/{masterId}/portfolio");
        List<String> salonPatterns = List.of(
                "/api/v1/salons/{salonId}/masters", "/api/v1/salons/{salonId}/services",
                "/api/v1/salons/{salonId}/services/{serviceDefId}/masters", "/api/v1/salons/{salonId}/reviews",
                "/api/v1/salons/{salonId}/reviews/summary", "/api/v1/salons/{salonId}/portfolio",
                "/api/v1/masters/by-salon/{salonId}");

        for (String pattern : masterPatterns) {
            assertThat(vars("GET", pattern, Map.of("masterId", REVIEW_MASTER.toString()))).as(pattern)
                    .containsEntry("masterId", NIL);
        }
        for (String pattern : salonPatterns) {
            assertThat(vars("GET", pattern, Map.of("salonId", REVIEW_SALON.toString()))).as(pattern)
                    .containsEntry("salonId", NIL);
            Map<String, String> real = Map.of("salonId", REAL_SALON.toString());
            assertThat(vars("GET", pattern, real)).as(pattern).isSameAs(real);
        }
    }

    @Test
    @DisplayName("malformed ids leave the vars untouched without throwing; non-canonical spellings Spring would accept are still hidden")
    void should_handleMalformedAndNonCanonicalIds() {
        flagged();
        for (String bad : new String[]{"", "not-a-uuid", "x".repeat(40), "1234", "a-b-c-d-e-f", UUID.randomUUID() + "0"}) {
            Map<String, String> in = Map.of("masterId", bad);
            assertThat(vars("GET", "/api/v1/masters/{masterId}", in)).as(bad).isSameAs(in);
        }
        assertThat(vars("GET", "/api/v1/masters/{masterId}", Map.of("masterId", " " + REVIEW_MASTER + " ")))
                .containsEntry("masterId", NIL);
        assertThat(vars("GET", "/api/v1/masters/{masterId}", Map.of("name", "x"))).containsEntry("name", "x");
    }
}
