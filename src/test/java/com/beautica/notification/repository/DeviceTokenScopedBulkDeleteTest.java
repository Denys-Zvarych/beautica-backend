package com.beautica.notification.repository;

import com.beautica.AbstractDataJpaTest;
import com.beautica.auth.Role;
import com.beautica.user.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jpa.test.autoconfigure.TestEntityManager;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Phase 791 D2 — the delete of bad tokens after a send never reaches another user's row. */
class DeviceTokenScopedBulkDeleteTest extends AbstractDataJpaTest {

    @Autowired
    private DeviceTokenRepository repo;

    @Autowired
    private TestEntityManager em;

    @Test
    @DisplayName("a token that moved to another user between the send and the delete stays")
    void should_keepOtherUsersToken_when_itIsInTheDeleteList() {
        User sender = user();
        User other = user();
        repo.upsertToken("own-bad-token", sender.getId(), "ANDROID");
        repo.upsertToken("moved-token", other.getId(), "ANDROID");

        repo.deleteByUserIdAndTokenIn(sender.getId(), List.of("own-bad-token", "moved-token"));
        em.clear();

        assertThat(repo.findActiveTokenSummaryByUserId(sender.getId())).isEmpty();
        assertThat(repo.findActiveTokenSummaryByUserId(other.getId()))
                .extracting(DeviceTokenRepository.DeviceTokenSummary::getToken)
                .containsExactly("moved-token");
    }

    private User user() {
        User user = new User("scoped-delete-" + UUID.randomUUID() + "@test.com", "$2a$10$hash",
                Role.CLIENT, "Device", "User", "+380501111111");
        em.persist(user);
        em.flush();
        return user;
    }
}
