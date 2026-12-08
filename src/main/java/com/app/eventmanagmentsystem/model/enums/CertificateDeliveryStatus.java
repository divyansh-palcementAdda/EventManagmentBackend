package com.app.eventmanagmentsystem.model.enums;

public enum CertificateDeliveryStatus {
    SCHEDULED,
    PROCESSING,
    PARTIALLY_SENT,
    COMPLETED,
    RETRY_WAIT,
    FAILED,
    CANCELLED,
    UNKNOWN
}
