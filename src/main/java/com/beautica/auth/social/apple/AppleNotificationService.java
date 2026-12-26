package com.beautica.auth.social.apple;

import com.beautica.auth.TokensValidAfterCache;
import com.beautica.auth.social.ProviderEmailAdopter;
import com.beautica.auth.social.AuthReplayGuard;
import com.beautica.auth.social.ReplayGuardKind;
import com.beautica.auth.social.SocialProvider;
import com.beautica.auth.social.SocialTokenInvalidException;
import com.beautica.auth.social.UserIdentity;
import com.beautica.auth.social.UserIdentityRepository;
import com.beautica.auth.social.VerifiedIdToken;
import com.beautica.user.RefreshTokenRepository;
import com.beautica.user.User;
import com.beautica.user.UserRepository;
import com.beautica.user.security.ContactChangeNotifier;
import com.beautica.common.exception.BusinessException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * B674 (D8, AUTH-110, AUTH-D34) — processes one Apple server-to-server notification.
 *
 * <p>The JWT is verified first ({@link AppleTokenVerifier#verifyNotification}: RS256, issuer, one of our bundle IDs,
 * issued within 24 h); any failure is a 400 (Apple must not retry a forged body), an unreachable JWKS stays a 503 (it
 * should retry). Then, in ONE transaction: the event is deduplicated ({@code APPLE_EVENT}, 30 d; {@code jti} when
 * present, else {@code sha256(sub|type|event_time)}) and applied, so a failure rolls the dedupe row back and Apple's
 * retry is processed.
 *
 * <ul>
 *   <li>{@code consent-revoked} / {@code account-delete} / {@code account-deleted}: delete the Apple identity, end every
 *       session ({@code tokens_valid_after} stamp + all refresh tokens deleted — there is no "current" access token on a
 *       server call), send the AUTH-117 {@code IDENTITY_UNLINKED} notice. The Beautica account is NEVER deleted
 *       (AUTH-D34). Apple already revoked the token, so nothing is queued.</li>
 *   <li>{@code email-disabled} / {@code email-enabled}: the identity's relay flag, in {@code event_time} order.</li>
 *   <li>unknown {@code sub} or type: INFO, 200.</li>
 * </ul>
 * B689 (D10, D18): every event locks the user row BEFORE the identity is loaded, and a revoke or relay event
 * re-applies the notifications-email rule in the same transaction. Only the event type is logged; never a subject,
 * email or token.
 */
@Service
public class AppleNotificationService {

    private static final Logger log = LoggerFactory.getLogger(AppleNotificationService.class);
    static final Duration DEDUPE_TTL = Duration.ofDays(30);
    private static final Set<String> REVOKING_TYPES = Set.of("consent-revoked", "account-delete", "account-deleted");
    private static final String EMAIL_DISABLED = "email-disabled";
    private static final String EMAIL_ENABLED = "email-enabled";
    private static final String USERS_EMAIL_UNIQUE = "users_email_key";
    /** 18 digits keep every match inside a long. */
    private static final Pattern EPOCH_MILLIS = Pattern.compile("\\d{1,18}");
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() {
    };

    private final AppleTokenVerifier verifier;
    private final AuthReplayGuard replayGuard;
    private final UserIdentityRepository identityRepository;
    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TokensValidAfterCache tokensValidAfterCache;
    private final ContactChangeNotifier contactChangeNotifier;
    private final ProviderEmailAdopter providerEmailAdopter;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate tx;

    public AppleNotificationService(AppleTokenVerifier verifier, AuthReplayGuard replayGuard,
                                    UserIdentityRepository identityRepository, UserRepository userRepository,
                                    RefreshTokenRepository refreshTokenRepository,
                                    TokensValidAfterCache tokensValidAfterCache,
                                    ContactChangeNotifier contactChangeNotifier,
                                    ProviderEmailAdopter providerEmailAdopter, ObjectMapper objectMapper,
                                    Clock clock, PlatformTransactionManager txManager) {
        this.verifier = verifier;
        this.replayGuard = replayGuard;
        this.identityRepository = identityRepository;
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.tokensValidAfterCache = tokensValidAfterCache;
        this.contactChangeNotifier = contactChangeNotifier;
        this.providerEmailAdopter = providerEmailAdopter;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.tx = new TransactionTemplate(txManager);
    }

    /**
     * @throws BusinessException 400 for a malformed or badly signed payload
     * @throws com.beautica.auth.social.SocialProviderUnavailableException 503 when Apple's keys are unreachable
     */
    public void process(String payload) {
        VerifiedIdToken token = verify(payload);
        Event event = parseEvent(token);
        try {
            tx.executeWithoutResult(status -> applyOnce(token, event));
        } catch (DataIntegrityViolationException e) {
            if (!Objects.toString(e.getMostSpecificCause().getMessage()).contains(USERS_EMAIL_UNIQUE)) {
                throw e;
            }
            // B689 (D18): the address to restore was taken between the check and the write. The attempt rolled back
            // whole (dedupe row too); the retry sees it taken.
            tx.executeWithoutResult(status -> applyOnce(token, event));
        }
    }

    private void applyOnce(VerifiedIdToken token, Event event) {
        Instant now = clock.instant();
        if (!replayGuard.firstUse(ReplayGuardKind.APPLE_EVENT, dedupeKey(token, event), now.plus(DEDUPE_TTL))) {
            log.info("Apple notification: duplicate event ignored");
            return;
        }
        // B689 (D10 lock order): the scalar user id, then the row lock, then the identity's first load.
        Optional<User> locked = event.subject() == null || event.subject().isBlank()
                ? Optional.empty()
                : identityRepository.findUserIdByProviderAndSubject(SocialProvider.APPLE, event.subject())
                        .flatMap(userRepository::findByIdForUpdate);
        Optional<UserIdentity> identity = locked.isEmpty()
                ? Optional.empty()
                : identityRepository.findByProviderAndSubject(SocialProvider.APPLE, event.subject());
        if (identity.isEmpty() || event.type() == null) {
            log.info("Apple notification: unknown account or type '{}', ignored", logSafe(event.type()));
            return;
        }
        User user = locked.get();
        UserIdentity apple = identity.get();
        if (REVOKING_TYPES.contains(event.type())) {
            unlinkAndEndSessions(user, apple, now);
        } else if (EMAIL_DISABLED.equals(event.type())) {
            applyRelay(user, apple, true, parseEventTime(event.eventTime()), now);
        } else if (EMAIL_ENABLED.equals(event.type())) {
            applyRelay(user, apple, false, parseEventTime(event.eventTime()), now);
        } else {
            log.info("Apple notification: unknown type '{}', ignored", logSafe(event.type()));
        }
    }

    /**
     * B689 (D10) — applies a relay event unless it is not later than the last applied one. Without a usable time a
     * disable still applies (stop managing a possibly dead relay) and an enable is ignored.
     */
    private void applyRelay(User user, UserIdentity apple, boolean disabled, Instant eventTime, Instant now) {
        if (eventTime == null && !disabled) {
            log.info("apple_relay_event_untimed");
            return;
        }
        if (eventTime != null && apple.getEmailRelayEventAt() != null
                && !eventTime.isAfter(apple.getEmailRelayEventAt())) {
            log.info("apple_relay_event_stale");
            return;
        }
        apple.setEmailRelayDisabled(disabled, now);
        if (eventTime != null) {
            apple.setEmailRelayEventAt(eventTime);
        }
        providerEmailAdopter.reconcileInTx(user, disabled
                ? ProviderEmailAdopter.Trigger.APPLE_RELAY_DISABLED
                : ProviderEmailAdopter.Trigger.APPLE_RELAY_ENABLED);
    }

    /** AUTH-D34: unlink Apple and end every session; the account stays. The caller holds the user row lock. */
    private void unlinkAndEndSessions(User user, UserIdentity identity, Instant now) {
        identityRepository.delete(identity);
        identityRepository.flush();
        user.setTokensValidAfter(now);
        refreshTokenRepository.deleteByUserId(user.getId());
        tokensValidAfterCache.invalidateAfterCommit(user.getId());
        contactChangeNotifier.identityUnlinked(user, SocialProvider.APPLE, identity.getEmail());
        providerEmailAdopter.reconcileInTx(user, ProviderEmailAdopter.Trigger.APPLE_REVOKED); // B689 D18
        log.info("Apple notification: Apple identity of user {} removed, sessions ended", user.getId());
    }

    /** B689 (D10) — a number or an all-digit string is epoch milliseconds; anything else or missing is {@code null}. */
    static Instant parseEventTime(Object value) {
        if (value instanceof Number number) {
            return Instant.ofEpochMilli(number.longValue());
        }
        if (value instanceof String text && EPOCH_MILLIS.matcher(text).matches()) {
            return Instant.ofEpochMilli(Long.parseLong(text));
        }
        return null;
    }

    /** {@code jti} when Apple sent one, else a hash of {@code sub|type|event_time}. */
    private static String dedupeKey(VerifiedIdToken token, Event event) {
        String jti = token.stringClaim("jti");
        if (jti != null && !jti.isBlank()) {
            return "jti:" + jti;
        }
        String joined = event.subject() + "|" + event.type() + "|" + event.eventTime();
        try {
            return "evt:" + HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable — JVM is non-compliant", e);
        }
    }

    /** The type comes from a signed token but is still free text: cap and flatten it before it reaches a log line. */
    private static String logSafe(String type) {
        if (type == null) {
            return "-";
        }
        String flat = type.replaceAll("[^A-Za-z0-9_-]", "_");
        return flat.length() > 40 ? flat.substring(0, 40) : flat;
    }

    private VerifiedIdToken verify(String payload) {
        try {
            return verifier.verifyNotification(payload);
        } catch (SocialTokenInvalidException e) {
            throw badPayload();
        }
    }

    private record Event(String type, String subject, String eventTime) {
    }

    private Event parseEvent(VerifiedIdToken token) {
        Object raw = token.claims().get("events");
        try {
            Map<String, Object> events = raw instanceof String s ? objectMapper.readValue(s, MAP)
                    : raw instanceof Map<?, ?> m ? objectMapper.convertValue(m, MAP) : null;
            if (events == null) {
                throw badPayload();
            }
            return new Event(text(events.get("type")), text(events.get("sub")), text(events.get("event_time")));
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw badPayload();
        }
    }

    private static String text(Object value) {
        return value == null ? null : value.toString();
    }

    private static BusinessException badPayload() {
        return new BusinessException(HttpStatus.BAD_REQUEST, "Invalid payload");
    }
}
