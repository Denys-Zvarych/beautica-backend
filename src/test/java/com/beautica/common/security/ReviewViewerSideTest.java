package com.beautica.common.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("ReviewViewerSide — unit")
class ReviewViewerSideTest {

    private static final UUID FLAGGED = UUID.randomUUID();

    private final ReviewAccountSnapshotRepository repository = mock(ReviewAccountSnapshotRepository.class);
    private final ReviewAccountRegistry registry = new ReviewAccountRegistry(repository, new io.micrometer.core.instrument.simple.SimpleMeterRegistry(), java.time.Clock.systemUTC());
    private final ReviewViewerSide side = new ReviewViewerSide(registry);

    private static UsernamePasswordAuthenticationToken tokenFor(Object details) {
        UsernamePasswordAuthenticationToken token = new UsernamePasswordAuthenticationToken(
                "u", null, AuthorityUtils.createAuthorityList("ROLE_CLIENT"));
        token.setDetails(details);
        return token;
    }

    private void load(Set<UUID> users) {
        when(repository.load()).thenReturn(new ReviewAccountRegistry.Snapshot(
                users, Set.of(), Set.of(), Set.of(), Set.of()));
        registry.refresh();
    }

    @Test
    @DisplayName("no authentication is the real side")
    void should_beRealSide_when_noAuthentication() {
        load(Set.of(FLAGGED));

        assertThat(side.reviewViewer(null)).isFalse();
    }

    @Test
    @DisplayName("an anonymous token is the real side")
    void should_beRealSide_when_anonymousToken() {
        load(Set.of(FLAGGED));
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken(
                "k", "anon", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));

        assertThat(side.reviewViewer(anonymous)).isFalse();
    }

    @Test
    @DisplayName("a flagged user id is the review side, an unflagged one the real side")
    void should_resolveSide_when_userIdKnown() {
        load(Set.of(FLAGGED));

        assertThat(side.reviewViewer(tokenFor(FLAGGED))).isTrue();
        assertThat(side.reviewViewer(tokenFor(UUID.randomUUID()))).isFalse();
    }

    @Test
    @DisplayName("non-UUID details never throw and are the real side")
    void should_beRealSide_when_detailsNotUuid() {
        load(Set.of(FLAGGED));

        assertThat(side.reviewViewer(tokenFor("not-a-uuid"))).isFalse();
    }

    @Test
    @DisplayName("a failed refresh keeps the previous snapshot")
    void should_keepSnapshot_when_refreshFails() {
        load(Set.of(FLAGGED));
        when(repository.load()).thenThrow(new IllegalStateException("db down"));

        registry.refresh();

        assertThat(side.reviewViewer(tokenFor(FLAGGED))).isTrue();
    }
}
