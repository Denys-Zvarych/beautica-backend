package com.beautica.clientnote.exception;

import com.beautica.common.exception.BusinessException;
import org.springframework.http.HttpStatus;

/**
 * Phase 622 — a client-note rule rejection carrying a machine-readable code (CLI-105, CLI-106, D8):
 * <ul>
 *   <li>{@link Code#CLIENT_NOTE_EMPTY} — 400, the write would leave neither text nor photo (removal is {@code DELETE});</li>
 *   <li>{@link Code#CLIENT_NOTE_NOT_WRITABLE} — 409, no note may be created on this booking yet / any more;</li>
 *   <li>{@link Code#CLIENT_NOTE_CONFLICT} — 409, a stale {@code version} or a concurrent write on the same note;</li>
 *   <li>{@link Code#CLIENT_NOTE_PHOTO_LIMIT_REACHED} — 409, the note already holds two photos.</li>
 * </ul>
 * {@code GlobalExceptionHandler} answers with {@code data = {"code": "<CODE>"}}; the message is a fixed constant and
 * never carries note content.
 */
public class ClientNoteException extends BusinessException {

    public enum Code {
        CLIENT_NOTE_EMPTY(HttpStatus.BAD_REQUEST, "A note needs text or at least one photo"),
        CLIENT_NOTE_NOT_WRITABLE(HttpStatus.CONFLICT, "A note cannot be created on this booking yet"),
        CLIENT_NOTE_CONFLICT(HttpStatus.CONFLICT, "The note was changed meanwhile; reload it and try again"),
        CLIENT_NOTE_PHOTO_LIMIT_REACHED(HttpStatus.CONFLICT, "A note holds at most 2 photos");

        private final HttpStatus status;
        private final String message;

        Code(HttpStatus status, String message) {
            this.status = status;
            this.message = message;
        }

        HttpStatus status() {
            return status;
        }

        String message() {
            return message;
        }
    }

    private final Code code;

    public ClientNoteException(Code code) {
        super(code.status(), code.message());
        this.code = code;
    }

    public Code getCode() {
        return code;
    }

    @Override
    public synchronized Throwable fillInStackTrace() {
        return this;
    }
}
