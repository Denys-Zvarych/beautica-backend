package com.beautica.common.cache;

import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import java.util.List;

/**
 * A page built from a partial answer (SRCH-E08): something could not be resolved in time, so rows may be
 * missing. Served like any page, but {@link IncompletePageExpiry} keeps it for 1 s only.
 */
public final class IncompletePage<T> extends PageImpl<T> {

    private static final long serialVersionUID = 1L;

    public IncompletePage(List<T> content, Pageable pageable, long total) {
        super(content, pageable, total);
    }
}
