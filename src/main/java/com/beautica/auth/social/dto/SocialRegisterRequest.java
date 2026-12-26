package com.beautica.auth.social.dto;

import com.beautica.common.validation.NoDigits;
import com.beautica.common.validation.PolicyVersionDate;
import com.beautica.common.validation.TermsConsentComplete;
import com.beautica.common.validation.TermsConsentPayload;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * B672 (D3, AUTH-101) — body of {@code POST /api/v1/auth/social/register}: the social ticket, the registration
 * ticket (phone proven by SMS code) and the same profile + consent fields as {@code RegisterRequest} (annotations
 * copied from it, R-MS11). No password. {@code businessName} is required for SALON_OWNER (checked in the service,
 * with the same 400 as {@code RegisterRequest}).
 *
 * <p>{@code socialTicket} deliberately has no format {@code @Pattern}: a malformed ticket must get the one
 * byte-identical {@code SOCIAL_TICKET_INVALID} (D4d), not a validation 400.
 */
@TermsConsentComplete
public record SocialRegisterRequest(
        @NotBlank(message = "Social ticket is required")
        @Size(max = 128, message = "Social ticket is invalid")
        String socialTicket,

        @NotBlank(message = "Registration ticket is required")
        @Size(max = 128, message = "Registration ticket is invalid")
        @Pattern(regexp = "^[A-Za-z0-9_-]*$", message = "Registration ticket is invalid")
        String registrationTicket,

        @NotNull(message = "Role is required")
        SocialRegistrationRole role,

        @NotBlank(message = "First name is required")
        @Size(max = 100, message = "First name must not exceed 100 characters")
        @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "First name must not contain control characters")
        @NoDigits(message = "First name must not contain a number")
        String firstName,

        @Size(max = 100, message = "Last name must not exceed 100 characters")
        @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "Last name must not contain control characters")
        @NoDigits(message = "Last name must not contain a number")
        String lastName,

        @Size(max = 255, message = "Business name must not exceed 255 characters")
        @Pattern(regexp = "^[^\\p{Cntrl}]*$", message = "Business name must not contain control characters")
        String businessName,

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
        String privacyPolicyVersion
) implements TermsConsentPayload {

    /** Tickets and the user's identity (PII) must never reach a log line. */
    @Override
    public String toString() {
        return "SocialRegisterRequest[role=" + role + ", termsAccepted=" + termsAccepted
                + ", termsVersion=" + termsVersion + ", privacyPolicyVersion=" + privacyPolicyVersion + "]";
    }
}
