package com.app.eventmanagmentsystem.exceptions;

import org.springframework.http.HttpStatus;

public class IdempotencyConflictException extends AppException {
    public IdempotencyConflictException(String message) {
        super("IDEMPOTENCY_KEY_CONFLICT", message, HttpStatus.CONFLICT);
    }
}
