package com.beautica.user;

import com.beautica.auth.social.SocialProvider;
import com.beautica.location.SettlementDisplayNames;
import com.beautica.location.entity.SettlementType;
import io.swagger.v3.oas.annotations.media.Schema;

import java.time.LocalDate;
import java.util.UUID;

/**
 * Authenticated self view returned by {@code GET/PATCH /api/v1/users/me}.
 *
 * <p>Phase 10.6: surfaces the taxonomy locality ({@code cityId} /
 * {@code districtId}) and — for INDEPENDENT_MASTER — the light structured
 * address so the caller can read back what it wrote. This is the account
 * owner's own record (never a {@code permitAll} response), so the FK and
 * address fields are safe to expose here (§I).
 *
 * <p>Resolved locality NAMES ({@code cityName}, {@code oblastName},
 * {@code districtName}) are surfaced alongside the FK ids so the mobile client
 * home hub can render the user's city without a second round-trip to the
 * taxonomy endpoints. {@code cityName}/{@code oblastName} are read straight off
 * the denormalised {@code users.city}/{@code users.region} columns (written by
 * {@code UserService.writeCityDisplayStrings} on every locality write — zero
 * extra query); {@code districtName} is resolved on demand only when a
 * {@code districtId} is present.
 *
 * <p>{@code oblastId} (the parent oblast UUID of {@code cityId}) is surfaced so
 * the mobile Location-edit screen can pre-select the oblast tier of the
 * oblast→city→district cascade directly, instead of scanning every oblast's city
 * list to discover which oblast owns the user's city. It is resolved on demand
 * only when a {@code cityId} is present (one scalar lookup), {@code null}
 * otherwise. This is the account owner's own record (never a {@code permitAll}
 * response), so exposing the oblast FK here is safe (§I).
 *
 * <p>Phase 265 adds {@code hasMasterProfile} — see the component's own javadoc below. Like every
 * other field here it describes the caller to themselves; it must never be copied onto a public
 * master or salon DTO, where the same fact is already expressed structurally by whether the person
 * appears in the roster at all.
 */
public record UserProfileResponse(
        UUID id,
        String email,
        String role,
        String firstName,
        String lastName,
        String phoneNumber,
        UUID cityId,
        UUID districtId,
        UUID oblastId,
        String cityName,
        String oblastName,
        String districtName,
        String street,
        String buildingNo,
        String locationNote,
        String bio,
        String instagram,
        String professionalTitle,
        boolean isActive,
        boolean emailVerified,
        UUID salonId,

        /**
         * Whether the signed-in user currently has an <em>active</em> master row of type
         * {@code SALON_OWNER} (Phase 265). Derived on every read from the row itself; there is
         * deliberately no {@code has_master_profile} column.
         *
         * <p><b>Always {@code true} for the owner of a live salon (Phase 346).</b> The owner is
         * always a master of their salon: {@code SalonService.createSalon} creates the active
         * owner-master row, the Phase 12.4 {@code POST}/{@code DELETE
         * /api/v1/salons/&#123;salonId&#125;/master} toggle was removed, and Flyway V192
         * reactivated any stray inactive owner row on a live salon. The field is kept for
         * contract compatibility; its removal is a later backlog item.
         *
         * <p>{@code false} for every non-{@code SALON_OWNER} role — a {@code CLIENT} or a
         * {@code SALON_ADMIN} has no owner-master row by construction, and an
         * {@code INDEPENDENT_MASTER}/{@code SALON_MASTER}'s row is of a different type.
         *
         * <p>It is a <b>render gate, not a data source</b>: the profile section it unlocks is fed
         * by {@code GET /api/v1/masters/me}, which Phase 265 widened to {@code SALON_OWNER} and
         * which already carries {@code bio}, {@code avgRating}, {@code reviewCount},
         * {@code professionalTitle} and {@code avatarUrl}. The boolean exists so the app does not
         * fire that call speculatively and take a 404 for a user with no owner-master row.
         */
        boolean hasMasterProfile,

        /**
         * Kind of the saved settlement ({@code cityId}) — so the client can prefix the label
         * («м.»/«смт»/«с.»/«с-ще») exactly as it does for a {@code GET /api/v1/settlements} row.
         * {@code null} when no {@code cityId} is set. Resolved per read from the cached
         * {@code SettlementDisplayNameResolver}; never stored on {@code users}.
         */
        @Schema(types = {"string", "null"}, nullable = true, description = "Kind of the saved settlement (cityId); "
                + "null when no cityId is set.")
        SettlementType citySettlementType,

        /**
         * Bare hromada adjective of the saved settlement («Шишацька»), populated ONLY when the
         * settlement's name is ambiguous within its oblast — the same rule as
         * {@code GET /api/v1/settlements}' {@code hromadaNameUk}. {@code null} otherwise, and when
         * no {@code cityId} is set. The oblast half of the label is {@link #oblastName}.
         */
        @Schema(types = {"string", "null"}, nullable = true, description = "Bare hromada adjective of the saved settlement, "
                + "populated only when its name is ambiguous within its oblast; null otherwise.")
        String cityHromadaNameUk,

        /**
         * The caller's own avatar — {@code users.avatar_url} (Phase 344). {@code null} when no
         * avatar is set. Read off the same {@code users} row as every other field here, so no
         * extra query. Written ONLY by {@code POST/DELETE /api/v1/media/avatar}, which take the
         * target from the JWT and nothing else — a personal avatar is self-only for every role.
         * {@code PATCH /users/me} deliberately does not accept it ({@link UpdateProfileRequest}
         * carries no such field).
         */
        @Schema(types = {"string", "null"}, nullable = true, description = "The caller's own avatar "
                + "URL (https); null when no avatar is set. Written only via /api/v1/media/avatar.")
        String avatarUrl,

        /** B516 (AUTH-45) — the phone was confirmed by SMS code ({@code users.phone_verified_at} set). */
        @Schema(description = "True once the phone was confirmed by an SMS code.")
        boolean phoneVerified,

        /**
         * B516 (AUTH-45, AUTH-D12) — the date (Europe/Kyiv) by which the phone must be confirmed: today for any role
         * without a verified phone (the app blocks), null once verified. Resolved by {@code PhoneRequirementPolicy}.
         */
        @Schema(types = {"string", "null"}, nullable = true, format = "date", description = "ISO date by which the "
                + "phone must be confirmed by SMS: today for any account without a verified phone, null once "
                + "verified.")
        LocalDate phoneRequiredBy,

        /**
         * B673 (D5, AUTH-107) — the account has a password ({@code users.password_hash} set). {@code false} for a
         * social-only account: the app shows «Створити пароль» instead of «Змінити пароль». A boolean about the
         * caller to themselves; never the hash, never copied onto a public DTO.
         */
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED, description = "True when the account has a password; "
                + "false for a social-only account (no password login until one is created).")
        boolean hasPassword,

        /** B689 (D6) — the provider that manages {@link #email} ({@code users.email_source}); null = none. */
        @Schema(types = {"string", "null"}, nullable = true, allowableValues = {"GOOGLE", "APPLE"},
                description = "Provider that manages the notifications email; null when the user manages it.")
        SocialProvider emailManagedBy
) {

    // NOTE — there is deliberately NO `from(User)` convenience overload.
    // It existed until the Phase 265 audit and hard-coded `hasMasterProfile = false`; the PATCH
    // write-back path (UserService#updateProfile, also reached by
    // IndependentMasterController#updateLocality) used it and therefore answered `false` for an
    // opted-in owner while GET /users/me answered `true` — one non-nullable field with two
    // meanings on the same wire type. A single four-argument factory forces every call site to
    // state what it knows about the flag, so the bug cannot silently come back through a
    // convenience shortcut. Callers with nothing to resolve pass `from(user, null, null, false, null, null)`
    // explicitly.

    /**
     * Builds a response with a pre-resolved {@code districtName} and
     * {@code oblastId}. The GET-profile read path resolves the district label
     * (only when {@code districtId != null}) and the oblast id (only when
     * {@code cityId != null}) and passes them here; {@code cityName}/
     * {@code oblastName} are always read off the denormalised
     * {@code users.city}/{@code users.region} columns.
     *
     * @param user             the account owner's record
     * @param districtName     resolved {@code name_uk} of the user's district, or
     *                         {@code null} when no district is set / unresolved
     * @param oblastId         resolved parent oblast id of the user's city, or
     *                         {@code null} when no city is set / unresolved
     * @param hasMasterProfile whether an active {@code SALON_OWNER}-type master row exists for
     *                         this user — resolved by the caller, since this record has no
     *                         repository access
     * @param settlement       resolved label parts of {@code user.getCityId()}, or {@code null}
     *                         when no city is set / unresolved — supplies
     *                         {@code citySettlementType} and {@code cityHromadaNameUk}
     * @param phoneRequiredBy  B516 — {@code PhoneRequirementPolicy#phoneRequiredBy} for this user, resolved by the
     *                         caller (no clock / config here)
     */
    public static UserProfileResponse from(
            User user, String districtName, UUID oblastId, boolean hasMasterProfile,
            SettlementDisplayNames settlement, LocalDate phoneRequiredBy) {
        return new UserProfileResponse(
                user.getId(),
                user.getEmail(),
                user.getRole().name(),
                user.getFirstName(),
                user.getLastName(),
                user.getPhoneNumber(),
                user.getCityId(),
                user.getDistrictId(),
                oblastId,
                user.getCity(),
                user.getRegion(),
                districtName,
                user.getStreet(),
                user.getBuildingNo(),
                user.getLocationNote(),
                user.getBio(),
                user.getInstagram(),
                user.getProfessionalTitle(),
                user.isActive(),
                user.isEmailVerified(),
                user.getSalonId(),
                hasMasterProfile,
                settlement == null ? null : settlement.settlementType(),
                settlement == null ? null : settlement.hromadaNameUk(),
                user.getAvatarUrl(),
                user.isPhoneVerified(),
                phoneRequiredBy,
                user.hasPassword(),
                user.getEmailSource()
        );
    }
}
