package com.beautica.clientnote.repository;

import java.util.UUID;

/** One row of {@link ClientNoteSql#NOTE_PAGE}: a readable note id (null on the empty-page row), the total, the scope flag. */
public interface ClientNoteRowProjection {

    UUID getNoteId();

    Long getTotal();

    Boolean getClientInScope();
}
