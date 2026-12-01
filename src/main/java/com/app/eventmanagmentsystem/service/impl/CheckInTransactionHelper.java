package com.app.eventmanagmentsystem.service.impl;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Supplier;

/**
 * Isolates transactional boundaries for batch check-in synchronization
 * and concurrency-safe idempotency recovery.
 */
@Component
public class CheckInTransactionHelper {

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public <T> T runInNewTransaction(Supplier<T> action) {
        return action.get();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public <T> T runInNewReadOnlyTransaction(Supplier<T> action) {
        return action.get();
    }
}
