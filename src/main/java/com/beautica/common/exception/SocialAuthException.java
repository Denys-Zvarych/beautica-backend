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
        IDENTITY_ALREADY_LINKED(HttpStatus.CONFLICT, "This account already has a sign-in method of this provider"),
        /** B687 (D9) — link-login into an account that has no password; answered only to a ticket holder. */
        PASSWORD_NOT_SET(HttpStatus.CONFLICT, "This account has no password yet"),
        /** B673 (D2, D17) — a provider ID token that failed verification on a SIGNED-IN route: 400, never 401. */
        SOCIAL_TOKEN_INVALID(HttpStatus.BAD_REQUEST, "Invalid sign-in token"),
        /** B673 (D3, AUTH-106, D11) — unlinking would leave the account with no sign-in method. */
        LAST_SIGN_IN_METHOD(HttpStatus.CONFLICT, "The last sign-in method cannot be removed"),
        /** B689 (D17) — a linked provider manages the notifications email: it cannot be changed by hand. */
        EMAIL_MANAGED_BY_PROVIDER(HttpStatus.CONFLICT, "The email is managed by a linked sign-in provider"),
        /** B673 (D10) — the account has no identity of the requested provider. */
        IDENTITY_NOT_FOUND(HttpStatus.NOT_FOUND, "This sign-in method is not linked to the account");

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
