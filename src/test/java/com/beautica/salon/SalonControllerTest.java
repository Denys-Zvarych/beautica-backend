package com.beautica.salon;

import com.beautica.TestConstants;
import com.beautica.auth.JwtAuthenticationFilter;
import com.beautica.auth.JwtTokenProvider;
import com.beautica.auth.Role;
import com.beautica.auth.dto.InviteResponse;
import com.beautica.common.security.AuthorizationService;
import com.beautica.config.WebMvcTestSupport;
import com.beautica.favorite.repository.FavoriteRepository;
import com.beautica.favorite.service.ProviderFavoriteDecorator;
import com.beautica.salon.controller.SalonController;
import com.beautica.salon.dto.CreateSalonRequest;
import com.beautica.salon.dto.PublicSalonResponse;
import com.beautica.salon.dto.SalonResponse;
import com.beautica.salon.dto.UpdateSalonRequest;
import com.beautica.salon.service.SalonService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code @WebMvcTest} slice for {@link SalonController}.
 *
 * <p>Migrated from {@code @SpringBootTest(RANDOM_PORT)} + Testcontainers to avoid the
 * full application-context startup cost (8–15 s per class). Authorization decisions that
 * previously required real DB data are now stubbed via {@code @MockitoBean AuthorizationService}.
 *
 * <p>Follow the pattern established in {@link com.beautica.user.UserControllerTest}:
 * pass-through filter overrides, {@code authentication()} post-processor for auth,
 * and {@code csrf()} on mutating requests.
 */
@WebMvcTest(SalonController.class)
@TestPropertySource(properties = "app.frontend.base-url=http://localhost:3000")
@Import({WebMvcTestSupport.class, ProviderFavoriteDecorator.class})
@DisplayName("SalonController — @WebMvcTest slice")
class SalonControllerTest {

    private static final Logger log = LoggerFactory.getLogger(SalonControllerTest.class);
    private static final String SALONS_URL = "/api/v1/salons";

    /**
     * Phase 10.6 reversal: {@code street} and {@code buildingNo} are now
     * {@code @NotBlank} on both {@link CreateSalonRequest} and
     * {@link UpdateSalonRequest}. Every request that must reach the service (or a
     * role/authz gate) has to carry a valid pair, so tests share these fixtures.
     * {@code locationNote} is intentionally never set — every happy path doubles
     * as proof that {@code locationNote} stays optional.
     */
    private static final String VALID_STREET = "вул. Хрещатик";
    private static final String VALID_BUILDING_NO = "1";

    // ── Security configuration ────────────────────────────────────────────────

    /**
     * Minimal {@link SecurityFilterChain} for the {@code @WebMvcTest} slice.
     *
     * <p>Mirrors the permit-all rules from production {@code SecurityConfig} for the
     * endpoints under test, while keeping CSRF disabled and session stateless so that
     * {@code SecurityMockMvcRequestPostProcessors.authentication()} injects auth tokens
     * correctly.
     *
     * <p>The pass-through {@link JwtAuthenticationFilter} is registered via
     * {@code addFilterBefore} so the filter chain position matches production, but the
     * filter itself is a no-op — authentication is injected directly by the test via
     * {@code authentication()}.
     */
    @TestConfiguration
    @EnableMethodSecurity
    static class SecurityConfig {

        @Bean
        SecurityFilterChain testSecurityFilterChain(HttpSecurity http,
                JwtAuthenticationFilter jwtFilter) throws Exception {
            return http
                    .csrf(AbstractHttpConfigurer::disable)
                    .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(auth -> auth
                            .requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}").permitAll()
                            .requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}/masters").permitAll()
                            // Phase 23.x: mirrors the production SecurityConfig public GET matcher for
                            // the booking-selection endpoint.
                            .requestMatchers(HttpMethod.GET, "/api/v1/salons/{salonId}/services/{serviceDefId}/masters").permitAll()
                            .anyRequest().authenticated())
                    .exceptionHandling(ex -> ex
                            .authenticationEntryPoint((req, res, exc) ->
                                    res.sendError(HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized")))
                    .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class)
                    .build();
        }
    }

    // ── Slice infrastructure ──────────────────────────────────────────────────

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private SalonService salonService;

    /** Backs the real {@link ProviderFavoriteDecorator} the controller composes post-cache. */
    @MockitoBean
    private FavoriteRepository favoriteRepository;

    @MockitoBean(name = "authz")
    private AuthorizationService authorizationService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    /**
     * B520: {@code POST /{salonId}/invite} carries {@code @RequireAppCheck}; the slice loads the interceptor but not
     * the guard, and an annotated handler without a guard fails closed (500). A no-op mock = App Check passes; the
     * ENFORCE behaviour is pinned by {@code AppCheckGuardIT}.
     */
    @MockitoBean
    private com.beautica.auth.appcheck.AppCheckGuard appCheckGuard;

    // Phase 23.x: SalonController now constructor-injects BookingMasterService for the
    // GET /{salonId}/services/{serviceDefId}/masters booking-selection endpoint. Without this
    // @MockitoBean the @WebMvcTest context fails to load (no bean of type BookingMasterService),
    // which previously took down all 33 tests in this class.
    @MockitoBean
    private com.beautica.booking.service.BookingMasterService bookingMasterService;

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static RequestPostProcessor authenticatedAs(UUID userId, String email, Role role) {
        var authority = new SimpleGrantedAuthority("ROLE_" + role.name());
        var token = new UsernamePasswordAuthenticationToken(email, null, List.of(authority));
        token.setDetails(userId);
        return authentication(token);
    }

    private SalonResponse stubSalonResponse(UUID salonId, String name) {
        // Phase 12.1: isPrimary added as the 17th component; false is the safe default for stubs.
        // oblastId (derived from cityId, never stored) added after cityId; null is the safe
        // default for stubs with no cityId set. Phase 343: coverImageUrl added after avatarUrl.
        return new SalonResponse(salonId, null, name, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, true, false, null, null, null);
    }

    // ── POST /api/v1/salons ───────────────────────────────────────────────────

    @Test
    @DisplayName("POST /api/v1/salons — 201 when SALON_OWNER sends valid body")
    void should_return201_when_validSalonCreation() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        var request = new CreateSalonRequest("My Salon", null, "Kyiv", null, null, null, null,
                TestConstants.DEFAULT_TEST_CITY_ID, null, VALID_STREET, VALID_BUILDING_NO, null);
        var stubResponse = stubSalonResponse(salonId, "My Salon");

        when(salonService.createSalon(eq(userId), any(CreateSalonRequest.class)))
                .thenReturn(stubResponse);

        log.debug("Act: POST {} as SALON_OWNER with name='My Salon'", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.name").value("My Salon"));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 403 when CLIENT token is used")
    void should_return403_when_clientTokenUsedToCreateSalon() throws Exception {
        var userId = UUID.randomUUID();
        // Valid body (street + buildingNo + cityId present) so the 403 is attributable to
        // the CLIENT role gate, not to bean validation — @Valid now fires before @PreAuthorize.
        var request = new CreateSalonRequest("Forbidden Salon", null, null, null, null, null, null,
                TestConstants.DEFAULT_TEST_CITY_ID, null, VALID_STREET, VALID_BUILDING_NO, null);

        log.debug("Act: POST {} as CLIENT — must be rejected with 403", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "client@beautica.test", Role.CLIENT))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("POST /api/v1/salons — 401 when no Authorization header")
    void should_return401_when_noTokenOnCreateSalon() throws Exception {
        var request = new CreateSalonRequest("Anon Salon", null, null, null, null, null, null, null, null, null, null, null);

        log.debug("Act: POST {} without credentials — unauthenticated request must be rejected", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when name is blank (fails @NotBlank validation)")
    void should_return400_when_nameIsBlank_onCreateSalon() throws Exception {
        var userId = UUID.randomUUID();

        log.debug("Act: POST {} with blank name — must fail @NotBlank and return 400", SALONS_URL);
        // street + buildingNo valid so the 400 is attributable to the blank name, not the required-address reversal.
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"\",\"city\":\"Kyiv\",\"street\":\"вул. Тестова\",\"buildingNo\":\"1\"}"))
                .andExpect(status().isBadRequest());
    }

    // ── GET /api/v1/salons/{id} ───────────────────────────────────────────────

    @Test
    @DisplayName("GET /api/v1/salons/{id} — 200 without authentication (public endpoint)")
    void should_return200_when_publicGetSalon() throws Exception {
        var salonId = UUID.randomUUID();
        var salon = buildSalonEntity(salonId, "Public Salon");
        // Controller now calls SalonService#getPublicSalon directly — DTO assembly (including
        // the oblastId resolution) moved into the service so it isn't duplicated per-controller.
        when(salonService.getPublicSalon(salonId)).thenReturn(PublicSalonResponse.from(salon, null, null));

        log.debug("Act: GET {}/{} without credentials — public endpoint", SALONS_URL, salonId);
        mockMvc.perform(get(SALONS_URL + "/" + salonId)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.name").value("Public Salon"))
                // The `bookable` flag was removed — client visibility lives in search/roster only.
                .andExpect(jsonPath("$.data.bookable").doesNotExist());
    }

    @Test
    @DisplayName("GET /api/v1/salons/{id} — 404 when salon does not exist")
    void should_return404_when_salonNotFound() throws Exception {
        var unknownId = UUID.randomUUID();
        when(salonService.getPublicSalon(unknownId))
                .thenThrow(new com.beautica.common.exception.NotFoundException("Salon not found"));

        log.debug("Act: GET {}/{} for a salon that does not exist", SALONS_URL, unknownId);
        mockMvc.perform(get(SALONS_URL + "/" + unknownId)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotFound());
    }

    // ── GET /api/v1/salons/{salonId}/services/{serviceDefId}/masters ──────────
    // Phase 23.x booking-selection endpoint. The @WebMvcTest slice proves only the HTTP
    // contract (public access, JSON shape, 404 passthrough); the schedule-usability filter
    // itself lives in BookingMasterService (a @MockitoBean here) and is covered end-to-end by
    // BookingMasterServiceIT against a real Postgres.

    @Test
    @DisplayName("GET /{salonId}/services/{serviceDefId}/masters — 200 with bookable master list, no authentication (public)")
    void should_return200WithBookableMasters_when_publicRequest() throws Exception {
        var salonId = UUID.randomUUID();
        var serviceDefId = UUID.randomUUID();
        var masterId = UUID.randomUUID();
        var masterServiceId = UUID.randomUUID();
        var bookable = new com.beautica.booking.dto.BookableMasterResponse(
                masterId, masterServiceId, "Олена", "Коваль", "Майстер манікюру",
                "https://cdn.example/a.jpg", new java.math.BigDecimal("4.80"), 12);
        when(bookingMasterService.getBookableMasters(salonId, serviceDefId))
                .thenReturn(List.of(bookable));

        log.debug("Act: GET {}/{}/services/{}/masters without credentials — public booking-selection endpoint",
                SALONS_URL, salonId, serviceDefId);
        mockMvc.perform(get(SALONS_URL + "/" + salonId + "/services/" + serviceDefId + "/masters")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].masterId").value(masterId.toString()))
                .andExpect(jsonPath("$.data[0].masterServiceId").value(masterServiceId.toString()))
                .andExpect(jsonPath("$.data[0].firstName").value("Олена"))
                .andExpect(jsonPath("$.data[0].lastName").value("Коваль"))
                .andExpect(jsonPath("$.data[0].avgRating").value(4.80))
                .andExpect(jsonPath("$.data[0].reviewCount").value(12));
    }

    @Test
    @DisplayName("GET /{salonId}/services/{serviceDefId}/masters — 200 with [] when no candidate is schedule-usable")
    void should_return200EmptyList_when_noBookableMasters() throws Exception {
        var salonId = UUID.randomUUID();
        var serviceDefId = UUID.randomUUID();
        when(bookingMasterService.getBookableMasters(salonId, serviceDefId)).thenReturn(List.of());

        log.debug("Act: GET {}/{}/services/{}/masters — all candidates scheduleless, expect 200 []",
                SALONS_URL, salonId, serviceDefId);
        mockMvc.perform(get(SALONS_URL + "/" + salonId + "/services/" + serviceDefId + "/masters")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    @Test
    @DisplayName("GET /{salonId}/services/{serviceDefId}/masters — 404 when salon/service does not resolve (service NotFoundException)")
    void should_return404_when_serviceDoesNotResolve() throws Exception {
        var salonId = UUID.randomUUID();
        var serviceDefId = UUID.randomUUID();
        when(bookingMasterService.getBookableMasters(salonId, serviceDefId))
                .thenThrow(new com.beautica.common.exception.NotFoundException("Service not found: " + serviceDefId));

        log.debug("Act: GET {}/{}/services/{}/masters for a service that does not resolve to this salon",
                SALONS_URL, salonId, serviceDefId);
        mockMvc.perform(get(SALONS_URL + "/" + salonId + "/services/" + serviceDefId + "/masters")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ── PATCH /api/v1/salons/{id} ─────────────────────────────────────────────

    @Test
    @DisplayName("PATCH /api/v1/salons/{id} — 403 when a different owner patches the salon")
    void should_return403_when_differentOwnerPatchesSalon() throws Exception {
        var attackerUserId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        // authz returns false for the attacker (different owner)
        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(false);

        // Valid body (street + buildingNo present) so the 403 is attributable to the
        // ownership gate, not bean validation — @Valid now fires before @PreAuthorize.
        var request = new UpdateSalonRequest("Hijacked", null, null, null, null,
                null, null, VALID_STREET, VALID_BUILDING_NO, null, null, null);

        log.debug("Act: PATCH {}/{} with attacker's token — different owner must be denied", SALONS_URL, salonId);
        mockMvc.perform(patch(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(attackerUserId, "attacker@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isForbidden());
    }

    // ── POST /api/v1/salons/{id}/invite ───────────────────────────────────────

    @Test
    @DisplayName("POST /api/v1/salons/{id}/invite — 201 when owner invites a phone; the phone reaches the service")
    void should_return201_when_ownerSendsInvite() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(true);
        when(salonService.inviteMaster(eq(userId), eq(salonId), eq("050 123 45 67"), eq(Role.SALON_MASTER)))
                .thenReturn(new InviteResponse("+380501234567", java.time.Instant.now().plusSeconds(86400)));

        String body = "{\"phone\":\"050 123 45 67\"}";

        log.debug("Act: POST {}/{}/invite as SALON_OWNER with a phone", SALONS_URL, salonId);
        mockMvc.perform(post(SALONS_URL + "/" + salonId + "/invite")
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.invitedPhone").value("+380501234567"));
    }

    @Test
    @DisplayName("POST /api/v1/salons/{id}/invite — 400 at the boundary when the phone carries letters")
    void should_return400_when_invitePhoneHasInvalidCharacters() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(true);

        String body = "{\"phone\":\"not-a-phone\"}";

        log.debug("Act: POST {}/{}/invite with a phone containing letters", SALONS_URL, salonId);
        mockMvc.perform(post(SALONS_URL + "/" + salonId + "/invite")
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isBadRequest());
    }

    // ── PATCH with SALON_ADMIN ────────────────────────────────────────────────

    @Test
    @DisplayName("PATCH /api/v1/salons/{id} — 200 when SALON_ADMIN patches the salon they belong to")
    void should_return200_when_salonAdminPatchesSalon() throws Exception {
        var adminUserId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(true);

        var updated = stubSalonResponse(salonId, "Updated By Admin");
        when(salonService.updateSalon(eq(adminUserId), eq(salonId), any(UpdateSalonRequest.class)))
                .thenReturn(updated);

        // Valid body with street + buildingNo but NO locationNote — this happy path also
        // proves the reversal did not make locationNote required on PATCH.
        var request = new UpdateSalonRequest("Updated By Admin", null, null, null, null,
                null, null, VALID_STREET, VALID_BUILDING_NO, null, null, null);

        log.debug("Act: PATCH {}/{} as SALON_ADMIN belonging to that salon", SALONS_URL, salonId);
        mockMvc.perform(patch(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(adminUserId, "admin@beautica.test", Role.SALON_ADMIN))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.name").value("Updated By Admin"));
    }

    // ── DELETE /api/v1/salons/{id} ────────────────────────────────────────────

    @Test
    @DisplayName("DELETE /api/v1/salons/{id} — 403 when SALON_ADMIN attempts to delete the salon")
    void should_return403_when_salonAdminDeletesSalon() throws Exception {
        var adminUserId = UUID.randomUUID();
        var salonId = UUID.randomUUID();

        log.debug("Act: DELETE {}/{} as SALON_ADMIN — admin must not be allowed to delete", SALONS_URL, salonId);
        mockMvc.perform(delete(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(adminUserId, "admin@beautica.test", Role.SALON_ADMIN))
                        .with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("DELETE /api/v1/salons/{id} — 204 when SALON_OWNER deactivates their own salon")
    void should_return204_when_salonOwnerDeletesOwnSalon() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(true);

        log.debug("Act: DELETE {}/{} as SALON_OWNER — must deactivate and return 204", SALONS_URL, salonId);
        mockMvc.perform(delete(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf()))
                .andExpect(status().isNoContent());
    }

    // ── GET /api/v1/salons/mine — deactivated salon excluded ─────────────────

    @Test
    @DisplayName("GET /api/v1/salons/mine — deactivated salon does not appear in listing")
    void should_notReturnDeactivatedSalon_when_listingSalons() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        var activeSalon = stubSalonResponse(salonId, "Active Salon");

        // First call: salon exists and is active.
        // Second call (after deactivation): service filters by isActive=true and returns nothing.
        when(salonService.getOwnerSalons(userId))
                .thenReturn(List.of(activeSalon))
                .thenReturn(List.of());

        when(authorizationService.canManageSalon(any(), eq(salonId))).thenReturn(true);

        // Verify the salon appears in the list before deactivation.
        log.debug("Arrange: GET {}/mine — salon {} must be present before deactivation", SALONS_URL, salonId);
        mockMvc.perform(get(SALONS_URL + "/mine")
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(salonId.toString()));

        // Act: deactivate the salon via DELETE.
        log.debug("Act: DELETE {}/{} — deactivates the salon", SALONS_URL, salonId);
        mockMvc.perform(delete(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf()))
                .andExpect(status().isNoContent());

        // Assert: the listing no longer contains the deactivated salon.
        log.debug("Assert: GET {}/mine — deactivated salon {} must be absent", SALONS_URL, salonId);
        mockMvc.perform(get(SALONS_URL + "/mine")
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0));
    }

    // ── POST salons — second salon ────────────────────────────────────────────

    @Test
    @DisplayName("POST /api/v1/salons — 201 on second salon creation when SALON_OWNER already owns one salon")
    void should_return201_when_salonOwnerCreatesSecondSalon() throws Exception {
        var userId = UUID.randomUUID();
        var secondSalonId = UUID.randomUUID();
        var request = new CreateSalonRequest("Second Salon", null, "Lviv", null, null, null, null,
                TestConstants.DEFAULT_TEST_CITY_ID, null, VALID_STREET, VALID_BUILDING_NO, null);
        var stubResponse = stubSalonResponse(secondSalonId, "Second Salon");

        when(salonService.createSalon(eq(userId), any(CreateSalonRequest.class)))
                .thenReturn(stubResponse);

        log.debug("Act: POST {} as SALON_OWNER who already owns one salon — multi-salon guard must be absent", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.name").value("Second Salon"));
    }

    // ── URL validation tests ──────────────────────────────────────────────────

    @Test
    @DisplayName("POST /api/v1/salons — 400 when instagramUrl uses javascript: scheme")
    void should_return400_when_instagramUrlUsesJavascriptScheme() throws Exception {
        var userId = UUID.randomUUID();
        // street + buildingNo + cityId valid so the 400 is attributable to the instagramUrl scheme,
        // not the required-address reversal or the cityId @NotNull.
        var request = new CreateSalonRequest("Insta Salon JS", null, "Kyiv", null, null, null, "javascript:alert(1)",
                TestConstants.DEFAULT_TEST_CITY_ID, null, VALID_STREET, VALID_BUILDING_NO, null);

        log.debug("Act: POST {} with instagramUrl='javascript:alert(1)' — must be rejected with 400", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when instagramUrl uses http: instead of https:")
    void should_return400_when_instagramUrlUsesHttpScheme() throws Exception {
        var userId = UUID.randomUUID();
        // street + buildingNo + cityId valid so the 400 is attributable to the http scheme,
        // not the required-address reversal or the cityId @NotNull.
        var request = new CreateSalonRequest("Insta Salon HTTP", null, "Kyiv", null, null, null, "http://instagram.com/testuser",
                TestConstants.DEFAULT_TEST_CITY_ID, null, VALID_STREET, VALID_BUILDING_NO, null);

        log.debug("Act: POST {} with instagramUrl='http://instagram.com/testuser' — must be rejected with 400", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isBadRequest());
    }

    // ── Invite role tests ─────────────────────────────────────────────────────

    @Test
    @DisplayName("POST /api/v1/salons/{id}/invite — 403 when SALON_MASTER calls invite endpoint")
    void should_return403_when_salonMasterCallsInviteEndpoint() throws Exception {
        var masterUserId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        // canManageSalon returns false for SALON_MASTER (role guard fires before the method)
        // The @PreAuthorize "hasAnyRole('SALON_OWNER','SALON_ADMIN') and @authz.canManageSalon(...)"
        // short-circuits on the role check before calling authz.
        when(authorizationService.canManageSalon(any(), any())).thenReturn(false);

        String body = "{\"phone\":\"+380501234567\"}";

        log.debug("Act: POST {}/{}/invite as SALON_MASTER — must be denied with 403", SALONS_URL, salonId);
        mockMvc.perform(post(SALONS_URL + "/" + salonId + "/invite")
                        .with(authenticatedAs(masterUserId, "master@beautica.test", Role.SALON_MASTER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("POST /api/v1/salons/{id}/invite — 403 when SALON_ADMIN invites into a different salon")
    void should_return403_when_salonAdminFromDifferentSalonInvites() throws Exception {
        var adminUserId = UUID.randomUUID();
        var salonBId = UUID.randomUUID();
        // Admin belongs to salon A, not salon B — authz denies
        when(authorizationService.canManageSalon(any(), eq(salonBId))).thenReturn(false);

        String body = "{\"phone\":\"+380501234567\"}";

        log.debug("Act: POST {}/{}/invite as SALON_ADMIN of a different salon — cross-salon invite must be denied", SALONS_URL, salonBId);
        mockMvc.perform(post(SALONS_URL + "/" + salonBId + "/invite")
                        .with(authenticatedAs(adminUserId, "admin@beautica.test", Role.SALON_ADMIN))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isForbidden());
    }

    // ── QA-MEDIUM: control-char @Pattern guard — POST create ─────────────────

    @Test
    @DisplayName("POST /api/v1/salons — 400 when name contains a control character")
    void should_return400_when_salonNameContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();

        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"My Salon\t\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when description contains a control character")
    void should_return400_when_salonDescriptionContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();

        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Name\",\"description\":\"Good desc bad\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when city contains a control character")
    void should_return400_when_legacyCityContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();

        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Name\",\"city\":\"Kyivwest\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when region contains a control character")
    void should_return400_when_legacyRegionContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();

        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Name\",\"region\":\"Kyivregion\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when address contains a control character")
    void should_return400_when_legacyAddressContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();

        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Name\",\"address\":\"Street 1floor 2\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ── QA-MEDIUM: control-char @Pattern guard — PATCH update ────────────────

    @Test
    @DisplayName("PATCH /api/v1/salons/{id} — 400 when name contains a control character")
    void should_return400_when_update_salonNameContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();

        mockMvc.perform(patch(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Bad\tName\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("PATCH /api/v1/salons/{id} — 400 when description contains a control character")
    void should_return400_when_update_salonDescriptionContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();

        mockMvc.perform(patch(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"description\":\"Bad desc\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("PATCH /api/v1/salons/{id} — 400 when city contains a control character")
    void should_return400_when_update_legacyCityContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();

        mockMvc.perform(patch(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"city\":\"Kyivbad\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("PATCH /api/v1/salons/{id} — 400 when region contains a control character")
    void should_return400_when_update_legacyRegionContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();

        mockMvc.perform(patch(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"region\":\"Kyivoblast\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("PATCH /api/v1/salons/{id} — 400 when address contains a control character")
    void should_return400_when_update_legacyAddressContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();

        mockMvc.perform(patch(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"address\":\"Streetbad\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ── QA-MEDIUM: Phase 10.3 structured-address fields — control-char guard ────

    @Test
    @DisplayName("POST /api/v1/salons — 400 when street contains a control character")
    void should_return400_when_salonStreetContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();
        // Newline in street — @Pattern(^[^\p{Cntrl}]*$) must reject before service is reached
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Salon\",\"buildingNo\":\"1\",\"street\":\"Khreshchatyk 1\\nbad\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when buildingNo contains a control character")
    void should_return400_when_salonBuildingNoContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();
        // NUL byte in buildingNo — @Pattern(^[^\p{Cntrl}]*$) must reject
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Salon\",\"street\":\"вул. Тестова\",\"buildingNo\":\"12\\u0000A\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when locationNote contains a control character")
    void should_return400_when_salonLocationNoteContainsControlCharacters() throws Exception {
        var userId = UUID.randomUUID();
        // Tab character in locationNote — @Pattern(^[^\p{Cntrl}]*$) must reject
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Salon\",\"street\":\"вул. Тестова\",\"buildingNo\":\"1\",\"locationNote\":\"near the park\\tbad\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ── Phase 20.x: instagramUrl widened validation ──────────────────────────
    // Before these two tests, no test anywhere in this class ever set instagramUrl to a
    // non-null value: the @Pattern widen (URL-only → handle-or-URL) had zero HTTP-boundary
    // coverage. SalonService is a @MockitoBean here, so normalisation itself is proven by
    // SalonServiceTest — this class proves @Valid actually lets a bare handle reach the
    // controller/service (201, not 400) and still rejects a value matching neither pattern.

    @Test
    @DisplayName("POST /api/v1/salons — 201 when instagramUrl is a bare @-prefixed handle (widened pattern)")
    void should_return201_when_salonInstagramIsBareAtHandle() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        var request = new CreateSalonRequest("My Salon", null, null, null, null, null, "@some.handle",
                TestConstants.DEFAULT_TEST_CITY_ID, null, VALID_STREET, VALID_BUILDING_NO, null);
        var stubResponse = stubSalonResponse(salonId, "My Salon");

        when(salonService.createSalon(eq(userId), any(CreateSalonRequest.class))).thenReturn(stubResponse);

        log.debug("Act: POST {} with instagramUrl='@some.handle' — must pass @Valid now that the pattern is widened", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true));

        ArgumentCaptor<CreateSalonRequest> captor = ArgumentCaptor.forClass(CreateSalonRequest.class);
        verify(salonService).createSalon(eq(userId), captor.capture());
        assertThat(captor.getValue().instagramUrl())
                .as("the raw (pre-normalisation) handle must reach the service unchanged — normalisation happens in SalonService")
                .isEqualTo("@some.handle");
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 when instagramUrl matches neither the handle nor the URL pattern")
    void should_return400_when_salonInstagramMatchesNeitherPattern() throws Exception {
        var userId = UUID.randomUUID();

        log.debug("Act: POST {} with an instagramUrl matching neither pattern — must still be rejected after the widen", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Name\",\"street\":\"вул. Тестова\",\"buildingNo\":\"1\",\"instagramUrl\":\"not a real value!!\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false));
    }

    // ── Phase 10.6 reversal — street + buildingNo now REQUIRED (@NotBlank) ────
    // Regression net for the address-required reversal on both create and update.
    // Before the change a city/district-only (or address-less) body was accepted;
    // it must now be a clean 400 at the DTO boundary via GlobalExceptionHandler.

    @Test
    @DisplayName("POST /api/v1/salons — 400 with errors.street + errors.buildingNo when both are absent (the reversed bug)")
    void should_return400WithFieldErrors_when_streetAndBuildingNoAbsent_onCreate() throws Exception {
        var userId = UUID.randomUUID();

        log.debug("Act: POST {} without street/buildingNo — the payload that used to succeed pre-reversal", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Salon\",\"city\":\"Kyiv\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errors.street").value("Street is required"))
                .andExpect(jsonPath("$.errors.buildingNo").value("Building number is required"));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 with errors.street when street is a blank string (@NotBlank, not merely null)")
    void should_return400_when_streetIsBlank_onCreate() throws Exception {
        var userId = UUID.randomUUID();

        log.debug("Act: POST {} with street='' — @NotBlank must reject an empty string, not only null", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Salon\",\"street\":\"\",\"buildingNo\":\"1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errors.street").value("Street is required"));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 201 when street + buildingNo present and locationNote omitted (locationNote stays optional)")
    void should_return201_when_streetAndBuildingNoPresentWithoutLocationNote_onCreate() throws Exception {
        var userId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        // No locationNote in the body — proves the reversal did not make locationNote required.
        var request = new CreateSalonRequest("Note-less Salon", null, null, null, null, null, null,
                TestConstants.DEFAULT_TEST_CITY_ID, null, VALID_STREET, VALID_BUILDING_NO, null);
        when(salonService.createSalon(eq(userId), any(CreateSalonRequest.class)))
                .thenReturn(stubSalonResponse(salonId, "Note-less Salon"));

        log.debug("Act: POST {} with street+buildingNo but no locationNote — must succeed (201)", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.data.name").value("Note-less Salon"));
    }

    @Test
    @DisplayName("PATCH /api/v1/salons/{id} — 400 with errors.street + errors.buildingNo when both are absent")
    void should_return400WithFieldErrors_when_streetAndBuildingNoAbsent_onUpdate() throws Exception {
        var ownerUserId = UUID.randomUUID();
        var salonId = UUID.randomUUID();
        // @Valid fires before @PreAuthorize, so the missing-address 400 is reached even
        // without stubbing authz. The service must never be invoked with a blank address.
        log.debug("Act: PATCH {}/{} with a name-only body — missing street/buildingNo must 400", SALONS_URL, salonId);
        mockMvc.perform(patch(SALONS_URL + "/" + salonId)
                        .with(authenticatedAs(ownerUserId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Renamed Salon\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errors.street").value("Street is required"))
                .andExpect(jsonPath("$.errors.buildingNo").value("Building number is required"));
    }

    // ── cityId @NotNull — "a salon must always have a city" invariant ─────────
    // Regression net for closing the create-path hole: before this change a
    // cityId-less POST /salons succeeded (rejection lived only inside
    // SalonService#createSalon → LocalityWriteValidator, never reached by these
    // controller-slice tests). Now @NotNull fires at the DTO boundary, before
    // the service is ever invoked. Two wire shapes are pinned separately because
    // they are not the same code path until Bean Validation normalises them:
    // an omitted key never populates the field, while an explicit JSON null does
    // deserialize and then hits the same @NotNull check — only reading the code
    // makes that equivalence obvious, so both are asserted.

    @Test
    @DisplayName("POST /api/v1/salons — 400 with errors.cityId when cityId is omitted entirely")
    void should_return400WithFieldError_when_cityIdOmitted_onCreate() throws Exception {
        var userId = UUID.randomUUID();

        log.debug("Act: POST {} with cityId key absent from the JSON body — must 400 on the @NotNull", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Salon\",\"street\":\"" + VALID_STREET
                                + "\",\"buildingNo\":\"" + VALID_BUILDING_NO + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errors.cityId").value("City is required"));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 with errors.cityId when cityId is an explicit JSON null")
    void should_return400WithFieldError_when_cityIdExplicitNull_onCreate() throws Exception {
        var userId = UUID.randomUUID();

        log.debug("Act: POST {} with cityId explicitly null (distinct wire shape from omission) — must 400", SALONS_URL);
        mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Salon\",\"cityId\":null,\"street\":\"" + VALID_STREET
                                + "\",\"buildingNo\":\"" + VALID_BUILDING_NO + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.errors.cityId").value("City is required"));
    }

    @Test
    @DisplayName("POST /api/v1/salons — 400 (not 500) when cityId is a malformed non-UUID string, via handleMessageNotReadable, without echoing the value")
    void should_return400_when_cityIdIsMalformedUuid_onCreate() throws Exception {
        var userId = UUID.randomUUID();

        // Jackson fails to deserialize "not-a-uuid" into UUID cityId — this throws
        // HttpMessageNotReadableException from the message converter, BEFORE @Valid /
        // @NotNull ever runs (the object never finishes constructing). That is a
        // different exception handler (handleMessageNotReadable) than the @NotNull
        // tests above (handleValidation), and it must produce a generic, non-echoing
        // message rather than reflecting the bad value back to the caller (§I/§N).
        log.debug("Act: POST {} with cityId='not-a-uuid' (malformed, not merely absent) — must 400 cleanly, not 500", SALONS_URL);
        var result = mockMvc.perform(post(SALONS_URL)
                        .with(authenticatedAs(userId, "owner@beautica.test", Role.SALON_OWNER))
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"Valid Salon\",\"cityId\":\"not-a-uuid\",\"street\":\"" + VALID_STREET
                                + "\",\"buildingNo\":\"" + VALID_BUILDING_NO + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                // Proves this took the malformed-body path, NOT the @NotNull path above:
                // handleValidation always populates `errors`; handleMessageNotReadable
                // never does (ApiResponse.errors is @JsonInclude(NON_NULL) and
                // ApiResponse.error(..) never sets it), so the whole key is absent from
                // the JSON rather than merely lacking a `cityId` entry.
                .andExpect(jsonPath("$.errors").doesNotExist())
                .andExpect(jsonPath("$.message").value("Request body is malformed or missing required fields"))
                .andReturn();

        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .as("response body must not echo the submitted malformed value back to the caller, body=%s", body)
                .doesNotContain("not-a-uuid");
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    /**
     * Builds a minimal {@link com.beautica.salon.entity.Salon} entity stub, passed to
     * {@link com.beautica.salon.dto.PublicSalonResponse#from} when stubbing
     * {@link SalonService#getPublicSalon} — the controller returns that service's result
     * directly (DTO assembly, including the {@code oblastId} resolution, lives in the service).
     */
    private com.beautica.salon.entity.Salon buildSalonEntity(UUID salonId, String name) {
        return com.beautica.salon.entity.Salon.builder()
                .cityId(TestConstants.DEFAULT_TEST_CITY_ID)
                .id(salonId)
                .name(name)
                .build();
    }
}
