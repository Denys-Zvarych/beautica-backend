package com.beautica.clientnote.repository;

import org.springframework.lang.Nullable;

import java.util.UUID;

/** Phase 622 — an account's display name parts; either may be blank. */
public record AuthorName(UUID userId, @Nullable String firstName, @Nullable String lastName) {

    public String fullName() {
        return ((firstName == null ? "" : firstName.strip()) + " " + (lastName == null ? "" : lastName.strip())).strip();
    }
}
