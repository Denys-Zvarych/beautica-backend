package com.beautica.auth.social;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.beautica.auth.TokenGenerator;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.security.MessageDigest;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@DisplayName("AuthReplayGuard.firstUseIdToken — keyed on the signature bytes (B687, D1)")
class AuthReplayGuardTest {

    private static final Instant NOW = Instant.parse("2026-12-19T12:00:00Z");

    private final AuthReplayGuardRepository repository = mock(AuthReplayGuardRepository.class);
    private final AuthReplayGuard guard = new AuthReplayGuard(repository, mock(TokenGenerator.class),
            Clock.fixed(NOW, ZoneOffset.UTC));

    @ParameterizedTest
    @EnumSource(value = ReplayGuardKind.class, mode = EnumSource.Mode.INCLUDE,
            names = {"GOOGLE_ID_TOKEN", "APPLE_ID_TOKEN"})
    @DisplayName("the stored key is the SHA-256 hex of the signature bytes")
    void should_storeHashOfSignatureBytes_when_idTokenKind(ReplayGuardKind kind) throws Exception {
        byte[] signature = {1, 2, 3};
        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(signature));
        when(repository.insertIfAbsentOrExpired(anyString(), anyString(), any(), any())).thenReturn(1);

        boolean first = guard.firstUseIdToken(kind, signature, NOW.plusSeconds(60));

        assertThat(first).isTrue();
        verify(repository).insertIfAbsentOrExpired(eq(kind.name()), eq(expected), eq(NOW.plusSeconds(60)), eq(NOW));
    }

    @ParameterizedTest
    @EnumSource(value = ReplayGuardKind.class, mode = EnumSource.Mode.EXCLUDE,
            names = {"GOOGLE_ID_TOKEN", "APPLE_ID_TOKEN"})
    @DisplayName("any non-ID-token kind is refused and nothing is stored")
    void should_reject_when_kindIsNotAnIdToken(ReplayGuardKind kind) {
        assertThatThrownBy(() -> guard.firstUseIdToken(kind, new byte[] {1}, NOW))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository);
    }

    @ParameterizedTest
    @EnumSource(value = ReplayGuardKind.class, mode = EnumSource.Mode.INCLUDE,
            names = {"GOOGLE_ID_TOKEN", "APPLE_ID_TOKEN"})
    @DisplayName("firstUse(String) refuses an ID-token kind and stores nothing")
    void should_rejectRawValue_when_idTokenKind(ReplayGuardKind kind) {
        assertThatThrownBy(() -> guard.firstUse(kind, "raw", NOW))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("missing signature bytes are refused")
    void should_reject_when_signatureEmpty() {
        assertThatThrownBy(() -> guard.firstUseIdToken(ReplayGuardKind.GOOGLE_ID_TOKEN, new byte[0], NOW))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(repository);
    }
}
