package com.beautica.common.exception;

/** {@code data} payload of an error envelope that carries only a machine-readable {@code code}. */
public record ErrorCodeResponse(String code) {}
