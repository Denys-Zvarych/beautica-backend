package com.beautica.user;

/**
 * S6 — the one operation Spring Data cannot derive: re-read an already-loaded refresh token FROM THE DATABASE under a
 * {@code PESSIMISTIC_WRITE} lock. A locking query would hand back the stale managed instance; {@code EntityManager#refresh}
 * overwrites its state with the committed row.
 */
public interface RefreshTokenRepositoryCustom {

    /**
     * Locks the token's row and overwrites {@code token} with its current state.
     *
     * <p>The "row deleted meanwhile" case (unlink / reset / logout) is reported by the return value, not an exception:
     * the repository proxy translates a declared exception into {@code JpaObjectRetrievalFailureException}.
     *
     * @return {@code true} when the token was re-read under the lock, {@code false} when its row no longer exists
     */
    boolean refreshForUpdate(RefreshToken token);
}
