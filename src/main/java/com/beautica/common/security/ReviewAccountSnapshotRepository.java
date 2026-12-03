package com.beautica.common.security;

import com.beautica.review.repository.ReviewSideSql;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * B590 — reads the (tiny) review-account side sets for {@link ReviewAccountRegistry}: flagged users, review-provider
 * masters and review salons, with their booking slugs. Plain id / slug columns only (native, no entity graph), so the
 * refresh job never touches a lazy association. Every statement is driven by the partial index
 * {@code ix_users_is_review_account}; with no account flagged each returns zero rows.
 */
@Repository
public class ReviewAccountSnapshotRepository {

    private static final String FLAGGED_USERS = "SELECT u.id FROM users u WHERE u.is_review_account";

    private static final String FLAGGED_MASTER_ROWS =
            "SELECT m.id, m.booking_slug FROM masters m WHERE m.id IN " + ReviewSideSql.FLAGGED_MASTERS;

    private static final String FLAGGED_SALON_ROWS =
            "SELECT s.id, s.booking_slug FROM salons s WHERE s.owner_id IN " + "(SELECT fo.id FROM users fo WHERE fo.is_review_account)";

    @PersistenceContext
    private EntityManager entityManager;

    /** The three side sets in one read-only transaction (a consistent view). */
    @Transactional(readOnly = true)
    public ReviewAccountRegistry.Snapshot load() {
        Set<UUID> userIds = new HashSet<>();
        for (Object row : entityManager.createNativeQuery(FLAGGED_USERS).getResultList()) {
            userIds.add((UUID) row);
        }
        Set<UUID> masterIds = new HashSet<>();
        Set<String> masterSlugs = new HashSet<>();
        collect(FLAGGED_MASTER_ROWS, masterIds, masterSlugs);
        Set<UUID> salonIds = new HashSet<>();
        Set<String> salonSlugs = new HashSet<>();
        collect(FLAGGED_SALON_ROWS, salonIds, salonSlugs);
        return new ReviewAccountRegistry.Snapshot(
                Set.copyOf(userIds), Set.copyOf(masterIds), Set.copyOf(salonIds),
                Set.copyOf(masterSlugs), Set.copyOf(salonSlugs));
    }

    private void collect(String sql, Set<UUID> ids, Set<String> slugs) {
        @SuppressWarnings("unchecked")
        List<Object[]> rows = entityManager.createNativeQuery(sql).getResultList();
        for (Object[] row : rows) {
            ids.add((UUID) row[0]);
            if (row[1] != null) {
                slugs.add(((String) row[1]).toLowerCase(Locale.ROOT));
            }
        }
    }
}
