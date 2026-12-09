package com.beautica.clientnote.controller;

import com.beautica.client.provider.service.ClientRef;
import com.beautica.clientnote.dto.ClientNoteBlockResponse;
import com.beautica.clientnote.dto.ClientNoteResponse;
import com.beautica.clientnote.dto.ClientNoteTextRequest;
import com.beautica.clientnote.dto.ClientNotesListResponse;
import com.beautica.clientnote.service.ClientNoteService;
import com.beautica.common.ApiResponse;
import com.beautica.common.security.AuthenticationUtils;
import com.beautica.common.web.PerViewerResponses;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.UUID;

/**
 * Phase 622 (CLI-105..111) — provider-private client notes, independent master only. HTTP only: every route is
 * {@code hasRole('INDEPENDENT_MASTER')} (SALON_OWNER, SALON_ADMIN, SALON_MASTER and CLIENT get the plain 403, D10);
 * the service proves the booking belongs to the caller (404 otherwise, no existence leak). Every response carries
 * {@code Cache-Control: no-store} (the body holds private text and presigned photo URLs).
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@Validated
@Tag(name = "Client notes", description = "Provider-private notes about a client, one per booking (independent master)")
public class ClientNoteController {

    private static final String INDEPENDENT_MASTER_ONLY = "hasRole('INDEPENDENT_MASTER')";

    private final ClientNoteService clientNoteService;

    @GetMapping("/bookings/{bookingId}/client-note")
    @PreAuthorize(INDEPENDENT_MASTER_ONLY)
    @Operation(operationId = "getClientNoteBlock", summary = "The note block of a booking (own booking only)",
            description = "This booking's note, else the newest readable note about the same client, how many notes "
                    + "the viewer can read about the client, and whether a note may be written on this booking now. "
                    + "Sent with `Cache-Control: no-store`.",
            security = @SecurityRequirement(name = "bearerAuth"))
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Not authenticated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
                    description = "Caller is not an INDEPENDENT_MASTER"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "Booking not found or not the caller's own"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "Rate limited (the per-user client read budget); see Retry-After")
    })
    public ResponseEntity<ApiResponse<ClientNoteBlockResponse>> getBlock(
            @PathVariable UUID bookingId, Authentication authentication) {
        return PerViewerResponses.ok(ApiResponse.ok(
                clientNoteService.getBlock(AuthenticationUtils.userId(authentication), bookingId)));
    }

    @PutMapping(value = "/bookings/{bookingId}/client-note", consumes = MediaType.APPLICATION_JSON_VALUE)
    @PreAuthorize(INDEPENDENT_MASTER_ONLY)
    @Operation(operationId = "putClientNote", summary = "Set the note text of a booking (own booking only)",
            description = "JSON `{text, version}`. Sets the text only; photos are untouched. `version` is the version of "
                    + "the last response (`null` = expect no note yet). Blank text clears the text, allowed only while a "
                    + "photo remains. A new note is allowed only on a COMPLETED booking or a CONFIRMED one that has "
                    + "started. Sent with `Cache-Control: no-store`.",
            security = @SecurityRequirement(name = "bearerAuth"))
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "CLIENT_NOTE_EMPTY (the write would leave neither text nor photo) or VALIDATION_ERROR "
                            + "(text too long or with control characters)"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Not authenticated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
                    description = "Caller is not an INDEPENDENT_MASTER"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "Booking not found or not the caller's own"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "CLIENT_NOTE_CONFLICT (stale or missing version) or CLIENT_NOTE_NOT_WRITABLE (create "
                            + "on a booking that is not completed / not started)"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "Rate limited (60 writes per 15 minutes per user); see Retry-After")
    })
    public ResponseEntity<ApiResponse<ClientNoteResponse>> putText(
            @PathVariable UUID bookingId, @Valid @RequestBody ClientNoteTextRequest request,
            Authentication authentication) {
        return PerViewerResponses.ok(ApiResponse.ok(clientNoteService.saveText(
                AuthenticationUtils.userId(authentication), bookingId, request.text(), request.version())));
    }

    @PostMapping(value = "/bookings/{bookingId}/client-note/photos", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(INDEPENDENT_MASTER_ONLY)
    @Operation(operationId = "addClientNotePhoto", summary = "Add one photo to the note of a booking (own booking only)",
            description = "Multipart: `file` (exactly one JPEG/PNG/WebP, 5 MB) and optional `version` (the version of the "
                    + "last response; omit when no note exists yet - a photo-only note is created, D4 window). At most "
                    + "2 photos per note. Sent with `Cache-Control: no-store`.",
            security = @SecurityRequirement(name = "bearerAuth"))
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "VALIDATION_ERROR (no file or more than one file part) or an invalid image "
                            + "(same codes as the portfolio add)"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Not authenticated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
                    description = "Caller is not an INDEPENDENT_MASTER"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "Booking not found or not the caller's own"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "CLIENT_NOTE_CONFLICT (stale or missing version), CLIENT_NOTE_NOT_WRITABLE (create on a "
                            + "booking that is not completed / not started) or CLIENT_NOTE_PHOTO_LIMIT_REACHED"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "413", description = "Photo over 5 MB"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "Rate limited (60 writes per 15 minutes per user); see Retry-After")
    })
    public ResponseEntity<ApiResponse<ClientNoteResponse>> addPhoto(
            @PathVariable UUID bookingId,
            @RequestParam(name = "file")
            @Size(min = 1, max = 1, message = "Exactly one file part is required")
            @Parameter(description = "The photo (JPEG, PNG or WebP, 5 MB)") List<MultipartFile> files,
            @RequestParam(name = "version", required = false) Long version,
            Authentication authentication) {
        ClientNoteResponse note = clientNoteService.addPhoto(
                AuthenticationUtils.userId(authentication), bookingId, files.get(0), version);
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .varyBy(HttpHeaders.AUTHORIZATION).body(ApiResponse.ok(note));
    }

    @DeleteMapping("/bookings/{bookingId}/client-note/photos/{photoId}")
    @PreAuthorize(INDEPENDENT_MASTER_ONLY)
    @Operation(operationId = "deleteClientNotePhoto", summary = "Remove one photo of the note of a booking",
            description = "`version` (required) is the version of the last response. Removing the last photo of a note "
                    + "without text is 400 CLIENT_NOTE_EMPTY (delete the whole note instead). Sent with "
                    + "`Cache-Control: no-store`.",
            security = @SecurityRequirement(name = "bearerAuth"))
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "400",
                    description = "CLIENT_NOTE_EMPTY (last photo of a note without text) or VALIDATION_ERROR (no version)"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Not authenticated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
                    description = "Caller is not an INDEPENDENT_MASTER"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "Booking not found or not the caller's own, or unknown photo"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "409",
                    description = "CLIENT_NOTE_CONFLICT (stale version or no note)"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "Rate limited (60 writes per 15 minutes per user); see Retry-After")
    })
    public ResponseEntity<ApiResponse<ClientNoteResponse>> deletePhoto(
            @PathVariable UUID bookingId, @PathVariable UUID photoId, @RequestParam("version") Long version,
            Authentication authentication) {
        return PerViewerResponses.ok(ApiResponse.ok(clientNoteService.deletePhoto(
                AuthenticationUtils.userId(authentication), bookingId, photoId, version)));
    }

    @DeleteMapping("/bookings/{bookingId}/client-note")
    @PreAuthorize(INDEPENDENT_MASTER_ONLY)
    @Operation(operationId = "deleteClientNote", summary = "Delete the note of a booking (own booking only)",
            description = "Removes the note and its photos. Sent with `Cache-Control: no-store`.",
            security = @SecurityRequirement(name = "bearerAuth"))
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "Deleted"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Not authenticated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
                    description = "Caller is not an INDEPENDENT_MASTER"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "Booking or note not found, or not the caller's own"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "429",
                    description = "Rate limited (60 writes per 15 minutes per user); see Retry-After")
    })
    public ResponseEntity<Void> delete(@PathVariable UUID bookingId, Authentication authentication) {
        clientNoteService.delete(AuthenticationUtils.userId(authentication), bookingId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping("/masters/me/clients/users/{userId}/notes")
    @PreAuthorize(INDEPENDENT_MASTER_ONLY)
    @Operation(operationId = "listClientNotesOfUser", summary = "The caller's notes about a registered client",
            description = "Newest booking first, unpaged, at most 200 (one note per booking). The client is the one on "
                    + "the client card (same identity). Sent with `Cache-Control: no-store`.",
            security = @SecurityRequirement(name = "bearerAuth"))
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Not authenticated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
                    description = "Caller is not an INDEPENDENT_MASTER"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "No booking of this client in the caller's scope")
    })
    public ResponseEntity<ApiResponse<ClientNotesListResponse>> listForUser(
            @PathVariable UUID userId, Authentication authentication) {
        return PerViewerResponses.ok(ApiResponse.ok(clientNoteService.listForClient(
                AuthenticationUtils.userId(authentication), new ClientRef.Registered(userId))));
    }

    @GetMapping("/masters/me/clients/guests/{bookingId}/notes")
    @PreAuthorize(INDEPENDENT_MASTER_ONLY)
    @Operation(operationId = "listClientNotesOfGuest", summary = "The caller's notes about a guest client",
            description = "The guest is identified by any of their bookings in the caller's scope. Newest booking "
                    + "first, unpaged, at most 200. Sent with `Cache-Control: no-store`.",
            security = @SecurityRequirement(name = "bearerAuth"))
    @ApiResponses({
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", useReturnTypeSchema = true),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "401", description = "Not authenticated"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "403",
                    description = "Caller is not an INDEPENDENT_MASTER"),
            @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "404",
                    description = "Unknown, out-of-scope or anonymised guest booking")
    })
    public ResponseEntity<ApiResponse<ClientNotesListResponse>> listForGuest(
            @PathVariable UUID bookingId, Authentication authentication) {
        return PerViewerResponses.ok(ApiResponse.ok(clientNoteService.listForClient(
                AuthenticationUtils.userId(authentication), new ClientRef.GuestAnchor(bookingId))));
    }
}
