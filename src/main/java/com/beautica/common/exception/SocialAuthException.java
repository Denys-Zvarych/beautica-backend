package com.beautica.common.exception;

import org.springframework.http.HttpStatus;

/**
 * B672 — social sign-in rejections the app branches on by {@code data.code} ({@link ErrorCodeResponse}). Each
 * {@link Code} fixes its HTTP status and a constant client message, so a throw site can never put a token, ticket or
 * provider value on the wire ({@code GlobalExceptionHandler#handleSocialAuth}). Token / ticket / outage failures have
 * their own standalone exceptions in {@code auth/social} (B671) and are mapped by the same advice.
 *
 * <p>Stack-trace capture is suppressed: flow-control exception translated straight to a response.
 */
public class SocialAuthException extends BusinessException {

    /** Stable codes; the message is human prose only, never parsed by a client. */
    public enum Code {
        /** D15 / AUTH-119 — the ticket's (or endpoint's) provider is switched off. */
        SOCIAL_PROVIDER_DISABLED(HttpStatus.FORBIDDEN, "Sign-in with this provider is not available"),
        /** D16 / AUTH-99 — the provider account is already linked to an account. */
        IDENTITY_IN_USE(HttpStatus.CONFLICT, "This sign-in method is already linked to an account"),
        /** D16 / AUTH-99 — the account already has an identity of this provider. */
        IDENTITY_ALREADY_LINKED(HttpStatus.CONFLICT, "This account already has a sign-in method of this provider");

        private final HttpStatus status;
        private final String clientMessage;

        Code(HttpStatus status, String clientMessage) {
            this.status = status;
            this.clientMessage = clientMessage;
        }

        public HttpStatus status() {
            return status;
        }

        public String clientMessage() {
            return clientMessage;
        }
    }

    private final Code code;

    public SocialAuthException(Code code) {
        super(code.status(), code.clientMessage());
        this.code = code;
    }

    public Code getCode() {
        return code;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
