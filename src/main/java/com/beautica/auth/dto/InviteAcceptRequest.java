package com.beautica.auth.dto;

import com.beautica.common.validation.NoDigits;
import com.beautica.common.validation.PhoneRegistrationPayload;
import com.beautica.common.validation.PhoneRegistrationShape;
import com.beautica.common.validation.PolicyVersionDate;
import com.beautica.common.validation.TermsConsentComplete;
import com.beautica.common.validation.TermsConsentPayload;
import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import com.beautica.common.validation.StrongPassword;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

@TermsConsentComplete
@PhoneRegistrationShape
public record InviteAcceptRequest(
        // max=512 mirrors invite_tokens.token VARCHAR(512) — the previous cap of 200
        // was under-sized and would reject valid HMAC-SHA256 hex tokens.
        @NotBlank(message = "Token is required")
        @Size(max = 512, message = "Token exceeds maximum allowed length")
        String token,

        // Fix MEDIUM-3: @Size(min=12) allowed dictionary passwords like "aaaaaaaaaaaa".
        // Replaced with @StrongPassword (same policy as RegisterRequest and
        // ResetPasswordRequest) so all three auth paths enforce identical strength rules
        // and can never diverge on a future policy change.
        // B672 (AUTH-104): optional at the field level — exactly one of password / socialTicket is required
        // (isExactlyOneCredential below), the same 400 VALIDATION_ERROR for "neither" and "both".
        @StrongPassword
        String password,

        @NotBlank(message = "First name is required")
        @Size(max = 100, message = "First name must be at most 100 characters")
        @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "First name must not contain control characters")
        @NoDigits(message = "First name must not contain a number")
        String firstName,

        @NotBlank(message = "Last name is required")
        @Size(max = 100, message = "Last name must be at most 100 characters")
        @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "Last name must not contain control characters")
        @NoDigits(message = "Last name must not contain a number")
        String lastName,

        // Legacy shape only; ignored with a registrationTicket (@PhoneRegistrationShape).
        @Size(max = 20, message = "Phone number must be at most 20 characters")
        @Pattern(regexp = "^[+\\d\\s\\-()]*$", message = "Phone number contains invalid characters")
        String phoneNumber,

        // Phase 442 — terms + privacy consent (Google Play UGC). Optional per component; the class-level
        // @TermsConsentComplete decides completeness and the app.auth.require-terms-consent window. The server
        // stamps terms_accepted_at from its own clock. Annotations copied from GuestBookingRequest.
        @AssertTrue(message = "Terms must be accepted")
        Boolean termsAccepted,

        @Size(max = 32)
        @Pattern(regexp = "^\\d{4}-\\d{2}-\\d{2}(\\.\\d{1,3})?$",
                message = "Terms version must look like 2026-10-20")
        @PolicyVersionDate(message = "Terms version must be a real date that is not in the future")
        String termsVersion,

        @Size(max = 32)
        @Pattern(regexp = "^\\d{4}-\\d{2}-\\d{2}(\\.\\d{1,3})?$",
                message = "Privacy policy version must look like 2026-10-20")
        @PolicyVersionDate
        String privacyPolicyVersion,

        // B514 (AUTH-41, AUTH-43) — the ticket from POST /auth/register/phone/otp/verify: the invitee proves a phone
        // before accept. B520 (AUTH-52): required for every invite (the service answers 400
        // REGISTRATION_TICKET_INVALID without it) and its phone must equal the invited one. The class-level
        // @PhoneRegistrationShape decides which shape is complete. Base64url, ~43 chars.
        @Size(max = 128, message = "Registration ticket is invalid")
        @Pattern(regexp = "^[A-Za-z0-9_-]*$", message = "Registration ticket is invalid")
        String registrationTicket,

        // B672 (AUTH-104) — a SIGNUP social ticket from POST /auth/social/{provider} in place of the password. No
        // format @Pattern: a malformed ticket must get the one byte-identical SOCIAL_TICKET_INVALID (D4d).
        @Size(max = 128, message = "Social ticket is invalid")
        String socialTicket
) implements TermsConsentPayload, PhoneRegistrationPayload {

    /**
     * The pre-phase-442 shape (no consent fields) — exactly what a legacy build sends. Keeps existing call sites
     * valid; over HTTP it passes only while {@code app.auth.require-terms-consent} is {@code false}.
     */
    public InviteAcceptRequest(String token, String password, String firstName, String lastName, String phoneNumber) {
        this(token, password, firstName, lastName, phoneNumber, null, null, null);
    }

    /** The pre-B514 shape (no {@code registrationTicket}). */
    public InviteAcceptRequest(String token, String password, String firstName, String lastName, String phoneNumber,
                               Boolean termsAccepted, String termsVersion, String privacyPolicyVersion) {
        this(token, password, firstName, lastName, phoneNumber, termsAccepted, termsVersion, privacyPolicyVersion,
                null);
    }

    /** The pre-B672 shape (no {@code socialTicket}). */
    public InviteAcceptRequest(String token, String password, String firstName, String lastName, String phoneNumber,
                               Boolean termsAccepted, String termsVersion, String privacyPolicyVersion,
                               String registrationTicket) {
        this(token, password, firstName, lastName, phoneNumber, termsAccepted, termsVersion, privacyPolicyVersion,
                registrationTicket, null);
    }

    public boolean hasSocialTicket() {
        return socialTicket != null && !socialTicket.isBlank();
    }

    /**
     * B672 (AUTH-104) Bean Validation hook: exactly one of {@code password} / {@code socialTicket}. Reported as the
     * ordinary 400 {@code VALIDATION_ERROR} (the message names no field value).
     */
    @JsonIgnore
    @Schema(hidden = true)
    @AssertTrue(message = "Exactly one of password and socialTicket is required")
    public boolean isExactlyOneCredential() {
        boolean hasPassword = password != null && !password.isBlank();
        return hasPassword != hasSocialTicket();
    }

    /**
     * Phase 442 audit — the password and invite token (and the user's identity, which is PII) must never reach a
     * log line: the default record {@code toString} would print every component, including {@code password} and
     * {@code token}.
     */
    @Override
    public String toString() {
        return "InviteAcceptRequest[termsAccepted=" + termsAccepted
                + ", termsVersion=" + termsVersion + ", privacyPolicyVersion=" + privacyPolicyVersion + "]";
    }
}
