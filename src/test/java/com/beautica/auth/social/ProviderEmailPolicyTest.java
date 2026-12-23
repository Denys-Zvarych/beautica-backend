package com.beautica.auth.social;

import com.beautica.user.User;
import com.beautica.user.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.beautica.auth.social.ProviderEmailPolicy.Rejection;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ProviderEmailPolicy — which linked provider wins (B689 D19)")
class ProviderEmailPolicyTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final Instant OLD = Instant.parse("2026-12-01T10:00:00Z");
    private static final Instant NEW = OLD.plusSeconds(60);
    private static final String GMAIL = "olena@gmail.com";
    private static final String RELAY = "r@privaterelay.appleid.com";

    @Mock private UserIdentityRepository identityRepository;
    @Mock private UserRepository userRepository;
    @Mock private SocialProviderGate gate;
    @Mock private User user;

    private ProviderEmailPolicy policy;

    @BeforeEach
    void setUp() {
        policy = new ProviderEmailPolicy(identityRepository, userRepository, gate);
        when(user.getId()).thenReturn(USER_ID);
        when(user.isPhoneVerified()).thenReturn(true);
        when(gate.isEmailAdoptionEnabled(any())).thenReturn(true);
    }

    private static UserIdentity identity(SocialProvider provider, String email, Instant createdAt) {
        return UserIdentity.link(USER_ID, provider, "sub-" + provider, email, true, false, createdAt);
    }

    private void linked(UserIdentity... identities) {
        when(identityRepository.findAllByUserId(USER_ID)).thenReturn(List.of(identities));
    }

    @Test
    @DisplayName("Apple wins when linked later")
    void should_pickApple_when_appleLinkedLater() {
        linked(identity(SocialProvider.GOOGLE, GMAIL, OLD), identity(SocialProvider.APPLE, RELAY, NEW));

        ProviderEmailPolicy.Selection selection = policy.winner(user);

        assertThat(selection.provider()).isEqualTo(SocialProvider.APPLE);
        assertThat(selection.email()).isEqualTo(RELAY);
        assertThat(selection.rejectionOf(SocialProvider.GOOGLE)).isEqualTo(Rejection.OUTRANKED);
    }

    @Test
    @DisplayName("Google wins when linked later")
    void should_pickGoogle_when_googleLinkedLater() {
        linked(identity(SocialProvider.APPLE, RELAY, OLD), identity(SocialProvider.GOOGLE, GMAIL, NEW));

        assertThat(policy.winner(user).provider()).isEqualTo(SocialProvider.GOOGLE);
    }

    @Test
    @DisplayName("Google wins when the link times tie")
    void should_pickGoogle_when_createdAtTies() {
        linked(identity(SocialProvider.APPLE, RELAY, OLD), identity(SocialProvider.GOOGLE, GMAIL, OLD));

        assertThat(policy.winner(user).provider()).isEqualTo(SocialProvider.GOOGLE);
    }

    @Test
    @DisplayName("the older provider is used when the newer address is taken")
    void should_fallBackToOlder_when_newerAddressTaken() {
        linked(identity(SocialProvider.GOOGLE, GMAIL, OLD), identity(SocialProvider.APPLE, RELAY, NEW));
        when(userRepository.existsByEmailOnOtherUser(eq(RELAY), eq(USER_ID))).thenReturn(true);

        ProviderEmailPolicy.Selection selection = policy.winner(user);

        assertThat(selection.provider()).isEqualTo(SocialProvider.GOOGLE);
        assertThat(selection.rejectionOf(SocialProvider.APPLE)).isEqualTo(Rejection.TAKEN);
    }

    @Test
    @DisplayName("the older provider is used when the newer flag is off")
    void should_fallBackToOlder_when_newerFlagOff() {
        linked(identity(SocialProvider.GOOGLE, GMAIL, OLD), identity(SocialProvider.APPLE, RELAY, NEW));
        when(gate.isEmailAdoptionEnabled(SocialProvider.APPLE)).thenReturn(false);

        assertThat(policy.winner(user).provider()).isEqualTo(SocialProvider.GOOGLE);
    }

    @Test
    @DisplayName("the older provider is used when the newer identity is blocked")
    void should_fallBackToOlder_when_newerBlocked() {
        UserIdentity apple = identity(SocialProvider.APPLE, RELAY, NEW);
        ReflectionTestUtils.setField(apple, "emailAdoptionBlocked", true);
        linked(identity(SocialProvider.GOOGLE, GMAIL, OLD), apple);

        ProviderEmailPolicy.Selection selection = policy.winner(user);

        assertThat(selection.provider()).isEqualTo(SocialProvider.GOOGLE);
        assertThat(selection.rejectionOf(SocialProvider.APPLE)).isEqualTo(Rejection.BLOCKED);
    }

    @Test
    @DisplayName("without a verified phone a newer Apple link loses to Google")
    void should_pickGoogle_when_newerAppleButNoVerifiedPhone() {
        linked(identity(SocialProvider.GOOGLE, GMAIL, OLD), identity(SocialProvider.APPLE, RELAY, NEW));
        when(user.isPhoneVerified()).thenReturn(false);

        assertThat(policy.winner(user).provider()).isEqualTo(SocialProvider.GOOGLE);
    }

    @Test
    @DisplayName("Apple alone without a verified phone wins nothing")
    void should_beEmpty_when_appleAloneWithoutVerifiedPhone() {
        linked(identity(SocialProvider.APPLE, RELAY, NEW));
        when(user.isPhoneVerified()).thenReturn(false);

        ProviderEmailPolicy.Selection selection = policy.winner(user);

        assertThat(selection.isEmpty()).isTrue();
        assertThat(selection.rejectionOf(SocialProvider.APPLE)).isEqualTo(Rejection.NOT_ELIGIBLE);
    }

    @Test
    @DisplayName("Apple alone with a verified phone wins")
    void should_pickApple_when_appleAloneWithVerifiedPhone() {
        linked(identity(SocialProvider.APPLE, RELAY, NEW));

        assertThat(policy.winner(user).provider()).isEqualTo(SocialProvider.APPLE);
    }

    @Test
    @DisplayName("an address over 255 characters is rejected as too long")
    void should_rejectAsTooLong_when_over255Characters() {
        linked(identity(SocialProvider.GOOGLE, "a".repeat(246) + "@gmail.com", NEW));

        assertThat(policy.winner(user).rejectionOf(SocialProvider.GOOGLE)).isEqualTo(Rejection.TOO_LONG);
    }

    @Test
    @DisplayName("no identity means no winner")
    void should_beEmpty_when_noIdentity() {
        linked();

        assertThat(policy.winner(user).isEmpty()).isTrue();
    }
}
