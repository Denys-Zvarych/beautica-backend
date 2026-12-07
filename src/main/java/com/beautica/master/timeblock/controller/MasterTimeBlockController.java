package com.beautica.master.timeblock.controller;

import com.beautica.common.ApiResponse;
import com.beautica.common.security.AuthenticationUtils;
import com.beautica.master.timeblock.dto.TimeBlockRequest;
import com.beautica.master.timeblock.dto.TimeBlockResponse;
import com.beautica.master.timeblock.service.MasterTimeBlockService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Phase 611 (SCH-71) — master calendar notes. HTTP only. Role-only gates here (reads also admit SALON_MASTER; writes
 * never SALON_MASTER or CLIENT); the service loads the master once and enforces ownership (Anti-Bug §D).
 */
@RestController
@RequestMapping("/api/v1/masters/{masterId}/time-blocks")
@RequiredArgsConstructor
@Tag(name = "Master calendar notes", description = "Private time blocks on a master's calendar")
public class MasterTimeBlockController {

    private final MasterTimeBlockService timeBlockService;

    @GetMapping
    @PreAuthorize("hasAnyRole('INDEPENDENT_MASTER','SALON_OWNER','SALON_ADMIN','SALON_MASTER')")
    @Operation(operationId = "listTimeBlocks", summary = "List calendar notes overlapping a window (at most 93 days)",
            security = @SecurityRequirement(name = "bearerAuth"))
    public ApiResponse<List<TimeBlockResponse>> list(
            @PathVariable UUID masterId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            Authentication auth) {
        UUID actorId = AuthenticationUtils.userId(auth);
        return ApiResponse.ok(timeBlockService.list(actorId, masterId, from, to));
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('INDEPENDENT_MASTER','SALON_OWNER','SALON_ADMIN')")
    @Operation(operationId = "createTimeBlock", summary = "Add a calendar note; 409 when it overlaps an active booking",
            security = @SecurityRequirement(name = "bearerAuth"))
    public ResponseEntity<ApiResponse<TimeBlockResponse>> create(
            @PathVariable UUID masterId, @Valid @RequestBody TimeBlockRequest request, Authentication auth) {
        UUID actorId = AuthenticationUtils.userId(auth);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.ok(timeBlockService.create(actorId, masterId, request)));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAnyRole('INDEPENDENT_MASTER','SALON_OWNER','SALON_ADMIN')")
    @Operation(operationId = "updateTimeBlock", summary = "Edit a calendar note; 409 when the new range overlaps an active booking",
            security = @SecurityRequirement(name = "bearerAuth"))
    public ApiResponse<TimeBlockResponse> update(
            @PathVariable UUID masterId, @PathVariable UUID id,
            @Valid @RequestBody TimeBlockRequest request, Authentication auth) {
        UUID actorId = AuthenticationUtils.userId(auth);
        return ApiResponse.ok(timeBlockService.update(actorId, masterId, id, request));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAnyRole('INDEPENDENT_MASTER','SALON_OWNER','SALON_ADMIN')")
    @Operation(operationId = "deleteTimeBlock", summary = "Delete a calendar note", security = @SecurityRequirement(name = "bearerAuth"))
    public ResponseEntity<Void> delete(@PathVariable UUID masterId, @PathVariable UUID id, Authentication auth) {
        UUID actorId = AuthenticationUtils.userId(auth);
        timeBlockService.delete(actorId, masterId, id);
        return ResponseEntity.noContent().build();
    }
}
