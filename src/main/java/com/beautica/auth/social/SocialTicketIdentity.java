package com.beautica.auth.social;

/** B671 — the provider identity a social ticket carries; every field except provider and subject may be null. */
public record SocialTicketIdentity(SocialProvider provider, String subject, String email, boolean emailVerified,
                                   boolean privateEmail, String givenName, String familyName,
                                   byte[] appleRefreshTokenEnc) {

    /** Google / profile shape: no Apple refresh token, not a private relay. */
    public static SocialTicketIdentity of(SocialProfile profile) {
        return new SocialTicketIdentity(profile.provider(), profile.subject(), profile.email(),
                profile.emailVerified(), false, profile.givenName(), profile.familyName(), null);
    }

    /** Provider only: subject, email, names and the encrypted Apple token never reach a log line. */
    @Override
    public String toString() {
        return "SocialTicketIdentity[provider=" + provider + "]";
    }
}
