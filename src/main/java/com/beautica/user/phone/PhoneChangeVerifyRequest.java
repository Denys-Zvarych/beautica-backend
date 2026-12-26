package com.beautica.user.phone;

import com.beautica.auth.social.dto.ReauthTokenDto;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * B516 — body of {@code POST /api/v1/users/me/phone/otp/verify}: the registration verify fields (same rules) plus the
 * optional {@code currentPassword}, required by the service for a phone CHANGE and ignored for a first add (AUTH-D19),
 * or, for an account with no password, the optional {@code reauthToken} (B672, AUTH-108).
 * Optional here so a first add keeps working without it; a missing one on a change is answered like a wrong one.
 */
public record PhoneChangeVerifyRequest(
        @NotBlank(message = "Phone is required")
        @Size(max = 32, message = "Phone must not exceed 32 characters")
        @Pattern(regexp = "^[+\\d\\s\\-().]*$", message = "Phone contains invalid characters")
        String phone,
        @NotBlank(message = "Code is required")
        @Pattern(regexp = "[0-9]{6}", message = "Code must be 6 digits")
        String code,
        @Size(max = 128, message = "Password must not exceed 128 characters")
        String currentPassword,
        @Valid
        ReauthTokenDto reauthToken
) {

    /** The pre-B672 shape (no {@code reauthToken}). */
    public PhoneChangeVerifyRequest(String phone, String code, String currentPassword) {
        this(phone, code, currentPassword, null);
    }

    /** The phone (PII), the code and the password must never reach a log line. */
    @Override
    public String toString() {
        return "PhoneChangeVerifyRequest[]";
    }
}
