package com.beautica.clientnote.dto;

import java.util.List;

/**
 * The notes list of one client (CLI-108): the viewer's readable notes, newest booking first, unpaged and capped at
 * {@value #MAX_ITEMS} (one note per booking). {@code authors} lists the distinct note authors (in this release: the
 * viewer); {@code viewerRole} lets the salon stage (624) widen the shape without a new field.
 */
public record ClientNotesListResponse(
        List<ClientNoteResponse> items,
        List<ClientNoteAuthorResponse> authors,
        ViewerRole viewerRole
) {

    public static final int MAX_ITEMS = 200;

    public enum ViewerRole {
        MASTER
    }
}
