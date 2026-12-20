package com.beautica.auth.social;

/** B671 — the provider identity a social ticket carries; every field except provider and subject may be null. */
public record SocialTicketIdentity(SocialProvider provider, String subject, String email, boolean emailVerified,
                                   boolean privateEmail, String givenName, String familyName,
                                   byte[] appleRefreshTokenEnc, String appleClientId) {

    /** No Apple client ID (tickets without a refresh token). */
    public SocialTicketIdentity(SocialProvider provider, String subject, String email, boolean emailVerified,
                                boolean privateEmail, String givenName, String familyName,
                                byte[] appleRefreshTokenEnc) {
        this(provider, subject, email, emailVerified, privateEmail, givenName, familyName, appleRefreshTokenEnc,
                null);
    }

    /** Google / profile shape: no Apple refresh token, not a private relay. */
    public static SocialTicketIdentity of(SocialProfile profile) {
        return new SocialTicketIdentity(profile.provider(), profile.subject(), profile.email(),
                profile.emailVerified(), false, profile.givenName(), profile.familyName(), null, null);
    }

    /** B674: the profile plus what the Apple code exchange / relay flag added. */
    public static SocialTicketIdentity of(SocialProfile profile, SocialSignInExtras extras) {
        return new SocialTicketIdentity(profile.provider(), profile.subject(), profile.email(),
                profile.emailVerified(), extras.privateEmail(), profile.givenName(), profile.familyName(),
                extras.refreshTokenEnc(), extras.appleClientId());
    }

    /** Provider only: subject, email, names and the encrypted Apple token never reach a log line. */
    @Override
    public String toString() {
        return "SocialTicketIdentity[provider=" + provider + "]";
    }
}
