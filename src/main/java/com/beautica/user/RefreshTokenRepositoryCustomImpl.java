package com.beautica.user;

import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityNotFoundException;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;

/** S6 — see {@link RefreshTokenRepositoryCustom}. */
public class RefreshTokenRepositoryCustomImpl implements RefreshTokenRepositoryCustom {

    @PersistenceContext
    private EntityManager entityManager;

    @Override
    public boolean refreshForUpdate(RefreshToken token) {
        try {
            entityManager.refresh(token, LockModeType.PESSIMISTIC_WRITE);
            return true;
        } catch (EntityNotFoundException e) {
            // Must be caught here, below the repository proxy, which would translate it to a Spring exception.
            return false;
        }
    }
}
