package com.beautica.master.controller;

import com.beautica.common.web.PerViewerResponses;
import com.beautica.common.exception.NotFoundException;
import com.beautica.booking.dto.AvailableSlotResponse;
import com.beautica.booking.dto.BookingResponse;
import com.beautica.booking.service.ScheduleOverrideConflictService;
import com.beautica.master.dto.AvailableSlotsResponse;
import com.beautica.booking.service.SlotCalculationService;
import com.beautica.common.ApiResponse;
import com.beautica.common.PageResponse;
import com.beautica.common.exception.BusinessException;
import com.beautica.common.security.AuthenticationUtils;
import com.beautica.favorite.service.ProviderFavoriteDecorator;
import com.beautica.master.dto.MasterDetailResponse;
import com.beautica.master.dto.MasterProfileUpdateRequest;
import com.beautica.master.dto.MasterPublicProfileResponse;
import com.beautica.master.dto.MasterSummaryResponse;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.MasterWorkingDayResponse;
import com.beautica.master.dto.OverrideConflictKind;
import com.beautica.master.dto.OverrideConflictPreviewResponse;
import com.beautica.master.dto.OverrideConflictQueryRequest;
import com.beautica.master.dto.RotateMasterRequest;
import com.beautica.master.dto.ScheduleOverrideRequest;
import com.beautica.master.dto.ScheduleOverrideResponse;
import com.beautica.master.dto.WeeklyScheduleRequest;
import com.beautica.master.dto.WeeklyScheduleResponse;
import com.beautica.master.dto.WorkingHoursRequest;
import com.beautica.master.dto.WorkingHoursResponse;
import com.beautica.master.entity.Master;
import com.beautica.master.service.MasterScheduleService;
import com.beautica.master.service.MasterService;
import com.beautica.user.UserService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/masters")
@RequiredArgsConstructor
@Validated
public class MasterController {

    private final MasterService masterService;
    private final MasterScheduleService masterScheduleService;
    private final SlotCalculationService slotCalculationService;
    private final ScheduleOverrideConflictService scheduleOverrideConflictService;
    private final UserService userService;
    private final ProviderFavoriteDecorator providerFavoriteDecorator;

    /**
     * The authenticated provider's own master profile.
     *
     * <p><b>Phase 265 — {@code SALON_OWNER} added to the role gate.</b> An owner who has opted in
     * as a master (since Phase 346 every owner of a live salon: the row is created with the
     * salon and is permanent) owns a {@code Master} row with
     * {@code masterType = SALON_OWNER}, and
     * {@link MasterService#getMyMasterDetail(UUID)} already resolves it through
     * {@code masterRepository.findActiveByUserIdWithUserAndSalon(userId)} — a finder with NO
     * {@code masterType} predicate. The annotation was therefore the <em>only</em> thing standing
     * between an owner and their own profile; nothing below this line needed to change.
     *
     * <p>Consequently an owner who never opted in, or who toggled the profile OFF (the row is
     * deactivated, never hard-deleted), gets <b>404</b> — not 403. The role gate no longer
     * distinguishes those cases, and must not: 403 would say "owners may not have master
     * profiles", which is false.
     *
     * <p><b>Where the 404 comes from (audit-fix cycle 2).</b> It used to be thrown by the service's
     * active-row lookup. The service now returns {@code Optional} so the empty result can be
     * NEGATIVELY CACHED — {@code @Cacheable} never stores an exception, so while it threw, an
     * opted-out owner paid an uncached DB round-trip on every hit — and this method raises the
     * identical {@code NotFoundException} on an empty Optional. The status codes are unchanged in
     * both directions: 404 for an opted-out owner, 403 for a {@code CLIENT} or {@code SALON_ADMIN}
     * denied by the {@code @PreAuthorize} above (which runs first and never reaches the service).
     * {@code MasterControllerTest} pins 404-not-403 explicitly.
     *
     * <p>Unwrapping here rather than in the service is deliberate and is not business logic: the
     * alternative — a throwing {@code getMyMasterDetail} delegating to the cached
     * {@code findMyMasterDetail} on the same bean — would be a self-invocation and would bypass the
     * cache proxy entirely (Anti-Bug §F-3), which is the exact defect this change exists to fix.
     *
     * <p>Scope note: only this read is widened. {@code PATCH /me/profile} and
     * {@code GET /me/calendar} keep their {@code SALON_MASTER}/{@code INDEPENDENT_MASTER} gates.
     *
     * @see com.beautica.user.UserProfileResponse#hasMasterProfile() the render gate the client
     *     reads first, so it does not fire a speculative call that 404s
     */
    @GetMapping("/me")
    @PreAuthorize("hasAnyRole('SALON_MASTER', 'INDEPENDENT_MASTER', 'SALON_OWNER')")
    public ApiResponse<MasterDetailResponse> getMyProfile(Authentication authentication) {
        UUID userId = AuthenticationUtils.userId(authentication);
        MasterDetailResponse profile = masterService.findMyMasterDetail(userId)
                .orElseThrow(() -> new NotFoundException("Master not found"));
        // Qase defect #25 — «Записів місяця» on the master hub. Attached HERE, outside the
        // `master-detail-by-user` cache `findMyMasterDetail` sits behind, because the profile is
        // stable and the count is not: baked into the cached entry it would survive every booking
        // the master takes and contradict their own calendar. This is also the only endpoint that
        // may carry it — the sibling `GET /masters/{masterId}` is `permitAll()`, and
        // `MasterDetailResponse.fromPublic` nulls the field for exactly that reason.
        return ApiResponse.ok(profile.withBookingsThisMonth(
                masterService.countBookingsInCurrentKyivMonth(profile.masterId())));
    }

    /**
     * Public master profile — no authentication required.
     * Address fields (street, buildingNo, locationNote, cityId, oblastId, districtId) are masked
     * for {@code SALON_MASTER} / {@code SALON_OWNER}, but returned in full for
     * {@code INDEPENDENT_MASTER} — an independent master's address is their discoverable
     * business location, matching what {@code GET /masters/me} / {@code GET /independent-masters/me}
     * return to the master themselves. {@code phoneNumber} is always masked on this endpoint.
     *
     * <p>{@code isFavorite} is attached HERE, after the shared {@code master-detail} cache read,
     * by {@link ProviderFavoriteDecorator} — never inside the cached service method, which would
     * leak one client's favourite to every other caller.
     */
    @GetMapping("/{masterId}")
    public ResponseEntity<ApiResponse<MasterDetailResponse>> getMasterDetail(
            @PathVariable UUID masterId, Authentication authentication) {
        MasterDetailResponse publicDetail =
                MasterDetailResponse.fromPublic(masterService.getMasterDetail(masterId));
        // Per-viewer body (isFavorite) on a shared public route → no-store + Vary: Authorization.
        return PerViewerResponses.ok(
                ApiResponse.ok(providerFavoriteDecorator.decorate(publicDetail, authentication)));
    }

    @GetMapping("/by-salon/{salonId}")
    public ApiResponse<PageResponse<MasterSummaryResponse>> getMastersBySalon(
            @PathVariable UUID salonId,
            @PageableDefault(size = 20) Pageable pageable
    ) {
        var page = masterService.getMastersByPage(salonId, pageable);
        return ApiResponse.ok(PageResponse.of(
                page.getContent(),
                page.getNumber(),
                page.getSize(),
                page.getTotalElements(),
                page.getTotalPages()
        ));
    }

    /**
     * @deprecated Phase 15.5 superseded the single-{@code WorkingHours}-per-weekday model with the
     * weekly-template + per-date-override model. Slot calculation now reads the new model exclusively,
     * so writes through this endpoint persist to the legacy {@code working_hours} table but <b>no longer
     * affect bookable availability</b>. Migrate clients to
     * {@code POST/PUT/DELETE /api/v1/masters/{masterId}/weekly-schedules}. Kept for backward-compat
     * until a cleanup phase removes it.
     */
    @Deprecated(forRemoval = true)
    @PatchMapping("/{masterId}/working-hours")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ApiResponse<List<WorkingHoursResponse>> upsertWorkingHours(
            @PathVariable UUID masterId,
            @Valid @RequestBody
            @Size(max = 7, message = "At most 7 working-hours entries (one per weekday) are allowed")
            List<WorkingHoursRequest> requests,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        return ApiResponse.ok(masterService.upsertWorkingHours(actorId, masterId, requests));
    }

    // ---- Phase 15.5: weekly-schedule endpoints ------------------------------------------

    @GetMapping("/{masterId}/weekly-schedules")
    @PreAuthorize("@authz.canReadMasterSchedule(authentication, #masterId)")
    public ApiResponse<List<WeeklyScheduleResponse>> getWeeklySchedules(
            @PathVariable UUID masterId
    ) {
        return ApiResponse.ok(masterScheduleService.listWeeklySchedules(masterId));
    }

    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "Rejected weekly template; branch on data.code (SCHEDULE_WINDOW_OVERLAP, "
                    + "SCHEDULE_RANGE_START_PAST, SCHEDULE_RANGE_END_TOO_FAR, SCHEDULE_RANGE_INVERTED, "
                    + "SCHEDULE_DAY_INVALID); other 400s keep the generic body",
            content = @io.swagger.v3.oas.annotations.media.Content(
                    schema = @io.swagger.v3.oas.annotations.media.Schema(
                            implementation = com.beautica.master.dto.ScheduleErrorEnvelope.class)))
    })
    @PostMapping("/{masterId}/weekly-schedules")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ResponseEntity<ApiResponse<WeeklyScheduleResponse>> createWeeklySchedule(
            @PathVariable UUID masterId,
            @Valid @RequestBody WeeklyScheduleRequest request,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        WeeklyScheduleResponse created =
                scheduleOverrideConflictService.upsertWeeklyScheduleUnderLock(actorId, masterId, null, request);
        return ResponseEntity.status(201).body(ApiResponse.ok(created));
    }

    @io.swagger.v3.oas.annotations.responses.ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
            description = "Rejected weekly template; branch on data.code (SCHEDULE_WINDOW_OVERLAP, "
                    + "SCHEDULE_RANGE_START_PAST, SCHEDULE_RANGE_END_TOO_FAR, SCHEDULE_RANGE_INVERTED, "
                    + "SCHEDULE_DAY_INVALID); other 400s keep the generic body",
            content = @io.swagger.v3.oas.annotations.media.Content(
                    schema = @io.swagger.v3.oas.annotations.media.Schema(
                            implementation = com.beautica.master.dto.ScheduleErrorEnvelope.class)))
    })
    @PutMapping("/{masterId}/weekly-schedules/{scheduleId}")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ApiResponse<WeeklyScheduleResponse> updateWeeklySchedule(
            @PathVariable UUID masterId,
            @PathVariable UUID scheduleId,
            @Valid @RequestBody WeeklyScheduleRequest request,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        return ApiResponse.ok(
                scheduleOverrideConflictService.upsertWeeklyScheduleUnderLock(actorId, masterId, scheduleId, request));
    }

    @DeleteMapping("/{masterId}/weekly-schedules/{scheduleId}")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ResponseEntity<ApiResponse<Void>> deleteWeeklySchedule(
            @PathVariable UUID masterId,
            @PathVariable UUID scheduleId,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        masterScheduleService.deleteWeeklySchedule(actorId, masterId, scheduleId);
        return ResponseEntity.noContent().build();
    }

    // ---- Phase 15.5: per-date override endpoints ----------------------------------------

    @GetMapping("/{masterId}/overrides")
    @PreAuthorize("@authz.canReadMasterSchedule(authentication, #masterId)")
    public ApiResponse<List<ScheduleOverrideResponse>> getOverrides(
            @PathVariable UUID masterId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to
    ) {
        return ApiResponse.ok(masterScheduleService.listOverrides(masterId, from, to));
    }

    /**
     * Idempotent upsert of a per-date override keyed by {@code {date}}. The path date is authoritative;
     * a body whose {@code date} disagrees with the path is rejected as a 400 to avoid an ambiguous write.
     *
     * <p><b>2026-07-26 design — booking-conflict cancellation.</b> Delegates to
     * {@link ScheduleOverrideConflictService#applyOverrideWithConflictHandling}, not directly to
     * {@link MasterScheduleService#upsertOverride}: the former OQ-1 "always allowed" rule is
     * reversed here — if the intended override would leave a {@code CONFIRMED} booking without
     * availability, the write is rejected with a 409 unless {@code request.cancelOverlapping()} is
     * {@code true}, in which case the override is written and every conflicting booking is declined,
     * atomically. See that service's javadoc for why the orchestration lives in the booking package.
     */
    @PutMapping("/{masterId}/overrides/{date}")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ApiResponse<ScheduleOverrideResponse> upsertOverride(
            @PathVariable UUID masterId,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @Valid @RequestBody ScheduleOverrideRequest request,
            Authentication authentication
    ) {
        if (!date.equals(request.date())) {
            throw new BusinessException("Path date must match the override body date");
        }
        UUID actorId = AuthenticationUtils.userId(authentication);
        return ApiResponse.ok(
                scheduleOverrideConflictService.applyOverrideWithConflictHandling(actorId, masterId, request));
    }

    /**
     * Read-only preview of which {@code CONFIRMED} bookings an intended override would orphan —
     * 2026-07-26 design, "schedule override over existing bookings". Guarded by the MANAGE gate
     * (not the read gate): this is a pre-write check, and it exposes client/guest identities, which
     * {@code canReadMasterSchedule} (granted to a read-only {@code SALON_MASTER}) is not scoped to
     * see. No writes, no side effects, no cache eviction — see
     * {@link ScheduleOverrideConflictService#previewConflicts}, which ALSO re-verifies management
     * authority inside the transaction (security audit finding 7) as defense in depth against a
     * future internal caller losing this controller's {@code @PreAuthorize} gate.
     */
    @PostMapping("/{masterId}/overrides/conflicts")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ApiResponse<OverrideConflictPreviewResponse> previewOverrideConflicts(
            @PathVariable UUID masterId,
            @Valid @RequestBody OverrideConflictQueryRequest request,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        if (request.kind() == OverrideConflictKind.CLEAR) {
            return ApiResponse.ok(scheduleOverrideConflictService.previewClearConflicts(
                    actorId, masterId, request.from(), request.to()));
        }
        return ApiResponse.ok(scheduleOverrideConflictService.previewConflicts(
                actorId, masterId, request.from(), request.to(), request.kind().toScheduleExceptionKind(),
                request.mode(), request.intervals(), request.times(), request.replaceExtraHours()));
    }

    @DeleteMapping("/{masterId}/overrides/{date}")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ResponseEntity<ApiResponse<Void>> clearOverride(
            @PathVariable UUID masterId,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(defaultValue = "false") boolean cancelOverlapping,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        scheduleOverrideConflictService.applyOverrideClearWithConflictHandling(
                actorId, masterId, date, cancelOverlapping);
        return ResponseEntity.noContent().build();
    }

    // ---- Phase 15.5: effective-availability read endpoint -------------------------------

    /**
     * The single endpoint the mobile Master-Schedule calendar reads to paint each date's state
     * (template / custom / day-off / no-schedule). Past dates are included (read-only) so history can
     * be greyed. Bounded to ≤366 days by the service layer.
     */
    @GetMapping("/{masterId}/effective-schedule")
    @PreAuthorize("@authz.canReadMasterSchedule(authentication, #masterId)")
    public ApiResponse<List<EffectiveDayResponse>> getEffectiveSchedule(
            @PathVariable UUID masterId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to
    ) {
        // ForDisplay: this is the surface the mobile day editor hydrates from, so it needs the Phase 15.12
        // display-only working window to rebuild a break flush against the edge of the working day. Every
        // other consumer of the resolver reduces to availability and calls the window-free variant.
        return ApiResponse.ok(masterScheduleService.resolveEffectiveRangeForDisplay(masterId, from, to));
    }

    /**
     * Phase 15.11: CLIENT-safe calendar day-gating — for every date in {@code [from, to]}, whether the
     * master is working, boolean only. {@code CLIENT} is deliberately blocked from
     * {@code /effective-schedule} above (no hours/intervals leak); this endpoint strips the schedule
     * detail down to a boolean in the service layer before it ever reaches this controller, so it is
     * open to any authenticated role — mirroring {@code GET /{masterId}/slots} below, which already
     * exposes bookable start times (strictly more detail than a working/non-working flag) to any
     * authenticated caller. Bounded to ≤366 days by the same guard {@code resolveEffectiveRange} applies.
     *
     * <p><b>Two modes, selected by the optional {@code serviceId}</b> — the response shape
     * ({@code [{date, working}]}) is identical in both:
     *
     * <ul>
     *   <li><b>{@code serviceId} ABSENT (schedule shape, unchanged).</b> {@code working} answers "does the
     *       master's schedule carry content on this date?" — no service duration, no bookings, no lead-time
     *       cutoff. This is what the MASTER's own schedule UI paints, and it stays backward-compatible.</li>
     *   <li><b>{@code serviceId} PRESENT (bookability).</b> {@code working} answers "could a client actually
     *       book THIS service on this date?" — the schedule minus CONFIRMED bookings must leave a
     *       free range that fits the service's effective duration, starting at/after the booking lead-time
     *       cutoff and within the booking horizon ({@code app.booking.max-days-ahead}). This is what the CLIENT's booking calendar must use:
     *       gating on the schedule-shape flag made today (past the cutoff) and fully-booked days look
     *       selectable, and the slot screen then had nothing to show.</li>
     * </ul>
     *
     * <p>The bookability mode shares ONE free-range computation and ONE cutoff with
     * {@code GET /{masterId}/slots} (both go through {@code SlotCalculationService}), so a day reported
     * {@code working = true} always has at least one slot on the slot endpoint, and vice versa. An unknown,
     * foreign or inactive {@code serviceId} 404s exactly as it does on {@code /slots}.
     *
     * <p><b>Window bounds differ per mode.</b> The {@code serviceId}-ABSENT mode keeps the shared ≤366-day
     * read window. The {@code serviceId}-PRESENT mode is additionally capped at <b>63 inclusive dates</b>
     * (400 beyond that): each day in that mode costs a slot walk, and its cache is keyed on the raw
     * {@code from}/{@code to}, so an unbounded window was both a per-request amplifier and a cache-eviction
     * lever ({@code SlotCalculationService#assertBookableSpan}). Two calendar months is more than the mobile
     * calendar — which pages month-by-month — ever requests. Both modes are throttled per IP by
     * {@code AuthRateLimitFilter} (shared with {@code /slots}).
     */
    @GetMapping("/{masterId}/working-days")
    @PreAuthorize("isAuthenticated()")
    public ApiResponse<List<MasterWorkingDayResponse>> getWorkingDays(
            @PathVariable UUID masterId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(name = "serviceId", required = false)
            @Size(max = SlotCalculationService.MAX_SERVICES_PER_VISIT,
                    message = "at most {max} services can be booked in a single visit")
            List<UUID> serviceIds
    ) {
        // Mode selection only — each branch delegates the whole decision to its owning service. The
        // cached methods live on two different beans, so dispatching here (rather than inside one of
        // them) also keeps every @Cacheable proxy effective (self-invocation would bypass AOP — §F-3).
        //  • serviceId ABSENT      → schedule-shape mode (unchanged).
        //  • one serviceId (N=1)   → cached single-service bookability day-gate (byte-for-byte legacy).
        //  • several serviceIds    → multi-service single-visit day-gate (BE-2), summed duration.
        List<MasterWorkingDayResponse> result;
        if (serviceIds == null || serviceIds.isEmpty()) {
            result = masterScheduleService.getClientWorkingDays(masterId, from, to);
        } else if (serviceIds.size() == 1) {
            result = slotCalculationService.getBookableWorkingDays(masterId, from, to, serviceIds.get(0));
        } else {
            result = slotCalculationService.getBookableWorkingDays(masterId, from, to, serviceIds);
        }
        return ApiResponse.ok(result);
    }

    @DeleteMapping("/{masterId}")
    @PreAuthorize("@authz.canManageMaster(authentication, #masterId)")
    public ResponseEntity<ApiResponse<Void>> deactivateMaster(
            @PathVariable UUID masterId,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        masterService.deactivateMaster(actorId, masterId);
        return ResponseEntity.noContent().build();
    }

    // Phase 21.3 — rotate a SALON_MASTER (or SALON_ADMIN-managed staff master) from their
    // current salon to another salon owned by the SAME owner. canManageMaster already enforces
    // that the actor (SALON_OWNER or SALON_ADMIN) has management authority over #masterId's
    // CURRENT salon. The destination salon's same-owner requirement is NOT expressible in this
    // SpEL gate (it depends on the request body, not a path variable) — MasterService
    // .rotateMasterToSalon enforces it via AuthorizationService.salonsShareOwner, and also
    // rejects INDEPENDENT_MASTER / the owner's own SALON_OWNER-type master row (out of scope).
    @PatchMapping("/{masterId}/salon")
    @PreAuthorize("@authz.canManageMaster(authentication, #masterId)")
    public ResponseEntity<ApiResponse<MasterSummaryResponse>> rotateMasterSalon(
            @PathVariable UUID masterId,
            @Valid @RequestBody RotateMasterRequest request,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        MasterSummaryResponse response =
                masterService.rotateMasterToSalon(actorId, masterId, request.destinationSalonId());
        return ResponseEntity.ok(ApiResponse.ok(response));
    }

    @GetMapping("/me/calendar")
    @PreAuthorize("hasAnyRole('SALON_MASTER', 'INDEPENDENT_MASTER')")
    public ApiResponse<PageResponse<BookingResponse>> getMasterCalendar(
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @PageableDefault(size = 20) Pageable pageable,
            Authentication authentication
    ) {
        long daysBetween = ChronoUnit.DAYS.between(from, to);
        if (daysBetween < 0) {
            throw new BusinessException("'from' must not be after 'to'");
        }
        if (daysBetween > 31) {
            throw new BusinessException("Date range cannot exceed 31 days");
        }
        // Bounds guard: reject extreme historical or future dates to prevent Caffeine cache-key flooding.
        // LocalDate.now() is acceptable here — this is a controller sanity check, not business logic.
        if (from.isBefore(LocalDate.now().minusYears(1))) {
            throw new BusinessException("Date range out of allowed bounds");
        }
        if (to.isAfter(LocalDate.now().plusYears(2))) {
            throw new BusinessException("Date range out of allowed bounds");
        }
        UUID actorId = AuthenticationUtils.userId(authentication);
        Master actor = masterService.getMasterByUserId(actorId);
        Page<BookingResponse> page = masterService.getMasterCalendar(actor.getId(), from, to, pageable);
        return ApiResponse.ok(PageResponse.of(
                page.getContent(),
                page.getNumber(),
                page.getSize(),
                page.getTotalElements(),
                page.getTotalPages()
        ));
    }

    /**
     * Bookable slots for a single-visit request of ONE or MORE services performed back-to-back by this
     * master (BE-2). {@code serviceId} is a repeatable query param: {@code ?serviceId=a&serviceId=b}
     * binds to an ordered {@code List}, and each candidate slot is sized to the SUM of the selected
     * services' durations (D4 buffer policy — see {@link SlotCalculationService}). A single
     * {@code ?serviceId=x} binds to a 1-element list and returns the exact legacy single-service result.
     *
     * <p>Mode dispatch is done HERE, not inside a {@code @Cacheable} method, so the single-service
     * ({@code N=1}) call still hits its cache proxy — a self-invocation would bypass AOP (§F-3), the same
     * reason {@link #getWorkingDays} dispatches its two modes in the controller.
     */
    @GetMapping("/{masterId}/slots")
    @PreAuthorize("isAuthenticated()")
    public ApiResponse<AvailableSlotsResponse> getAvailableSlots(
            @PathVariable UUID masterId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam("serviceId")
            @NotEmpty(message = "at least one serviceId is required")
            @Size(max = SlotCalculationService.MAX_SERVICES_PER_VISIT,
                    message = "at most {max} services can be booked in a single visit")
            List<UUID> serviceIds
    ) {
        List<AvailableSlotResponse> slots = serviceIds.size() == 1
                ? slotCalculationService.getAvailableSlots(masterId, date, serviceIds.get(0))
                : slotCalculationService.getAvailableSlots(masterId, date, serviceIds);
        return ApiResponse.ok(new AvailableSlotsResponse(date, slots));
    }

    /**
     * Updates the authenticated salon master's public profile fields.
     *
     * <p>Mirrors the {@code PATCH /api/v1/independent-masters/me/profile} endpoint
     * that serves {@code INDEPENDENT_MASTER}. {@code SALON_MASTER} has no other
     * self-service route to update bio, phone, or Instagram handle.
     *
     * <p>Delegates to {@link UserService#updateMasterProfile} — the same service
     * method used by the independent master path. The service carries a union role
     * backstop ({@link UserService#MASTER_PROFILE_WRITE_ROLES}: INDEPENDENT_MASTER, SALON_MASTER,
     * SALON_OWNER) that admits {@code SALON_MASTER} and rejects every other role, and sharing the implementation is
     * intentional: the DB columns written ({@code phone_number}, {@code bio},
     * {@code instagram}) are role-agnostic.
     *
     * @param request        validated profile update body (phone required; bio, instagram optional)
     * @param authentication Spring Security context — carries the user UUID
     * @return updated public-profile fields wrapped in {@link ApiResponse}
     */
    @PatchMapping("/me/profile")
    @PreAuthorize("hasRole('SALON_MASTER')")
    public ResponseEntity<ApiResponse<MasterPublicProfileResponse>> updateMyProfile(
            @Valid @RequestBody MasterProfileUpdateRequest request,
            Authentication authentication
    ) {
        UUID userId = AuthenticationUtils.userId(authentication);
        MasterPublicProfileResponse updated = userService.updateMasterProfile(userId, request);
        return ResponseEntity.ok(ApiResponse.ok(updated));
    }
}
