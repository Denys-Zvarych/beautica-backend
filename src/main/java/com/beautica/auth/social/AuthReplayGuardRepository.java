package com.beautica.auth.social;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;

/** B671 (D4) — atomic single-use statements over {@code auth_replay_guard}; each returns the affected row count. */
public interface AuthReplayGuardRepository extends JpaRepository<AuthReplayGuardEntry, AuthReplayGuardEntry.Key> {

    /**
     * Inserts the row, or revives an EXPIRED one (a swept-late row never blocks a legitimate first use, R-BS13).
     * 1 = first use; 0 = a live row exists = replay.
     */
    @Modifying
    @Query(value = """
            INSERT INTO auth_replay_guard (key_hash, kind, expires_at)
            VALUES (:keyHash, :kind, :expiresAt)
            ON CONFLICT (kind, key_hash)
            DO UPDATE SET expires_at = EXCLUDED.expires_at
            WHERE auth_replay_guard.expires_at <= :now
            """, nativeQuery = true)
    int insertIfAbsentOrExpired(@Param("kind") String kind, @Param("keyHash") String keyHash,
                                @Param("expiresAt") Instant expiresAt, @Param("now") Instant now);

    /** 1 = a live row was removed (the single use); 0 = unknown or expired. */
    @Modifying
    @Query(value = "DELETE FROM auth_replay_guard WHERE key_hash = :keyHash AND kind = :kind AND expires_at > :now",
            nativeQuery = true)
    int deleteLive(@Param("kind") String kind, @Param("keyHash") String keyHash, @Param("now") Instant now);

    /** Cleanup sweep; rides the expires_at index. */
    @Modifying
    @Query(value = "DELETE FROM auth_replay_guard WHERE expires_at < :cutoff", nativeQuery = true)
    int deleteExpiredBefore(@Param("cutoff") Instant cutoff);
}
