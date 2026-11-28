package com.beautica.master.controller;

import com.beautica.booking.service.ScheduleOverrideConflictService;
import com.beautica.common.ApiResponse;
import com.beautica.common.security.AuthenticationUtils;
import com.beautica.master.dto.AddExtraHoursRequest;
import com.beautica.master.dto.EffectiveDayResponse;
import com.beautica.master.dto.ExtraHoursConflictQueryRequest;
import com.beautica.master.dto.ExtraHoursRequest;
import com.beautica.master.dto.ExtraHoursResponse;
import com.beautica.master.dto.OverrideConflictPreviewResponse;
import com.beautica.master.service.ScheduleExtraHoursService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Phase 561: provider-only «додаткові години» (extra hours) endpoints under {@code /api/v1/masters/{masterId}}.
 * HTTP only — parse, delegate, return. Lives apart from {@link MasterController} so that controller's already
 * wide dependency set (and every slice test that wires it) stays untouched.
 *
 * <p><b>Authz.</b> Reads: {@code canReadMasterSchedule} (false for {@code CLIENT}); every write and the
 * conflict preview: {@code canManageMasterSchedule} (false for {@code SALON_MASTER} and {@code CLIENT}) — the
 * schedule.md § 2 roles rows. The services re-check management authority inside the transaction (defence in
 * depth).
 *
 * <p><b>Booking conflicts.</b> {@code PUT}/{@code DELETE} can strand {@code CONFIRMED} bookings, so they go
 * through {@link ScheduleOverrideConflictService} (409 unless {@code cancelOverlapping}, SCH-44); {@code /add}
 * only adds, so it never conflicts, but it takes the same per-master lock through
 * {@link ScheduleOverrideConflictService#addExtraHoursUnderLock} (SCH-43).
 */
@RestController
@RequestMapping("/api/v1/masters")
@RequiredArgsConstructor
@Validated
public class MasterExtraHoursController {

    private final ScheduleExtraHoursService extraHoursService;
    private final ScheduleOverrideConflictService scheduleOverrideConflictService;

    /** Every stored extras set within {@code [from, to]} (≤ 366 days, enforced by the service), by date. */
    @GetMapping("/{masterId}/extra-hours")
    @PreAuthorize("@authz.canReadMasterSchedule(authentication, #masterId)")
    public ApiResponse<List<ExtraHoursResponse>> getExtraHours(
            @PathVariable UUID masterId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to
    ) {
        return ApiResponse.ok(extraHoursService.listExtraHours(masterId, from, to));
    }

    /** «Додати години»: stores {@code requested − base}, merged into the existing extras; never conflicts. */
    @PostMapping("/{masterId}/extra-hours/{date}/add")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ApiResponse<EffectiveDayResponse> addExtraHours(
            @PathVariable UUID masterId,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @Valid @RequestBody AddExtraHoursRequest request,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        return ApiResponse.ok(scheduleOverrideConflictService.addExtraHoursUnderLock(actorId, masterId, date, request));
    }

    /** Replaces the date's extras exactly (the schedule-screen edit); 409 unless {@code cancelOverlapping}. */
    @PutMapping("/{masterId}/extra-hours/{date}")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ApiResponse<ExtraHoursResponse> replaceExtraHours(
            @PathVariable UUID masterId,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @Valid @RequestBody ExtraHoursRequest request,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        return ApiResponse.ok(scheduleOverrideConflictService.applyExtraHoursReplaceWithConflictHandling(
                actorId, masterId, date, request));
    }

    /** Removes the date's extras (idempotent); 409 unless {@code cancelOverlapping} when it strands bookings. */
    @DeleteMapping("/{masterId}/extra-hours/{date}")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ResponseEntity<ApiResponse<Void>> deleteExtraHours(
            @PathVariable UUID masterId,
            @PathVariable @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(name = "cancelOverlapping", defaultValue = "false") boolean cancelOverlapping,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        scheduleOverrideConflictService.applyExtraHoursDeleteWithConflictHandling(
                actorId, masterId, date, cancelOverlapping);
        return ResponseEntity.noContent().build();
    }

    /**
     * Read-only preview of the bookings an intended extras set (empty = remove) would strand. MANAGE gate, not
     * read: it exposes client/guest identities, exactly like {@code POST /overrides/conflicts}.
     */
    @PostMapping("/{masterId}/extra-hours/conflicts")
    @PreAuthorize("@authz.canManageMasterSchedule(authentication, #masterId)")
    public ApiResponse<OverrideConflictPreviewResponse> previewExtraHoursConflicts(
            @PathVariable UUID masterId,
            @Valid @RequestBody ExtraHoursConflictQueryRequest request,
            Authentication authentication
    ) {
        UUID actorId = AuthenticationUtils.userId(authentication);
        return ApiResponse.ok(scheduleOverrideConflictService.previewExtraHoursConflicts(actorId, masterId, request));
    }
}
