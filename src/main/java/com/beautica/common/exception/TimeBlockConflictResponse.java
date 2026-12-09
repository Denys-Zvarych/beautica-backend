package com.beautica.common.exception;

import java.util.List;

/** {@code data} of the 409 for {@link TimeBlockBookingConflictException}. */
public record TimeBlockConflictResponse(String code, List<TimeBlockBookingConflictException.Conflict> conflicts) {
}
