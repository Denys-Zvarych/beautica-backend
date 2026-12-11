package com.beautica.clientnote.dto;

import java.util.List;

/**
 * The notes list of one client (CLI-108): the viewer's readable notes, newest booking first, unpaged and capped at
 * {@value #MAX_ITEMS} (one note per booking). {@code authors} lists the distinct note authors (incl. former masters on the salon page);
 * {@code viewerRole} lets the app label the page.
 */
public record ClientNotesListResponse(
        List<ClientNoteResponse> items,
        List<ClientNoteAuthorResponse> authors,
        ViewerRole viewerRole
) {

    public static final int MAX_ITEMS = 200;

    /** {@code MASTER} = an independent / salon master (own notes); {@code OWNER} / {@code ADMIN} = the salon-wide page (624). */
    public enum ViewerRole {
        MASTER, OWNER, ADMIN
    }
}
