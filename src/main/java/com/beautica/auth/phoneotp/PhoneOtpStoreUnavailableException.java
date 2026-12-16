package com.beautica.auth.phoneotp;

import com.beautica.common.exception.BusinessException;
import com.beautica.common.exception.ServiceUnavailableMessages;
import org.springframework.http.HttpStatus;

/**
 * AUTH-96 — the OTP attempt reservation could not be written (database busy or unreachable). The code was neither
 * compared nor burnt, so a retry works. Rendered as 503 with the generic unavailable message by the existing
 * {@code BusinessException} handler; the password-reset caller translates it to the unknown-number decoy (AUTH-12).
 */
public class PhoneOtpStoreUnavailableException extends BusinessException {

    public PhoneOtpStoreUnavailableException() {
        super(HttpStatus.SERVICE_UNAVAILABLE, ServiceUnavailableMessages.GENERIC);
    }
}
