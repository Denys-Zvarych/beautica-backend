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
                profile.emailVerified(), false, storedName(profile, profile.givenName()),
                storedName(profile, profile.familyName()), null, null);
    }

    /** B674: the profile plus what the Apple code exchange / relay flag added. */
    public static SocialTicketIdentity of(SocialProfile profile, SocialSignInExtras extras) {
        return new SocialTicketIdentity(profile.provider(), profile.subject(), profile.email(),
                profile.emailVerified(), extras.privateEmail(), storedName(profile, profile.givenName()),
                storedName(profile, profile.familyName()), extras.refreshTokenEnc(), extras.appleClientId());
    }

    /**
     * B687 (D4) — only Apple's names are kept (it sends them once, AUTH-109), clamped to the column; Google's are read
     * again from each token for the suggested name, so storing them would be unused personal data.
     */
    private static String storedName(SocialProfile profile, String name) {
        return profile.provider() == SocialProvider.APPLE ? SuggestedName.clamp(name) : null;
    }

    /** Provider only: subject, email, names and the encrypted Apple token never reach a log line. */
    @Override
    public String toString() {
        return "SocialTicketIdentity[provider=" + provider + "]";
    }
}
