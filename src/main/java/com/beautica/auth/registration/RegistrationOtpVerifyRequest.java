package com.beautica.auth.registration;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** B514 — body of {@code POST /api/v1/auth/register/phone/otp/verify}. Same phone rules as the send request. */
public record RegistrationOtpVerifyRequest(
        @NotBlank(message = "Phone is required")
        @Size(max = 32, message = "Phone must not exceed 32 characters")
        @Pattern(regexp = "^[+\\d\\s\\-().]*$", message = "Phone contains invalid characters")
        String phone,

        @NotBlank(message = "Code is required")
        @Pattern(regexp = "[0-9]{6}", message = "Code must be 6 digits")
        String code,

        // B672 (D4b) — a live SIGNUP social ticket; used only when the phone is already registered (the 409 path).
        // No format @Pattern: an unusable ticket is ignored, never a distinguishable validation error.
        @Size(max = 128, message = "Social ticket is invalid")
        String socialTicket
) {

    /** The pre-B672 shape (no {@code socialTicket}). */
    public RegistrationOtpVerifyRequest(String phone, String code) {
        this(phone, code, null);
    }

    /** The phone (PII) and the code must never reach a log line. */
    @Override
    public String toString() {
        return "RegistrationOtpVerifyRequest[]";
    }
}
