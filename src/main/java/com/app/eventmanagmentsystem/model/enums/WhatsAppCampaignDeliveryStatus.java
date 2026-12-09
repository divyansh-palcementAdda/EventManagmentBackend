package com.app.eventmanagmentsystem.model.enums;

public enum WhatsAppCampaignDeliveryStatus {
    PENDING,
    SCHEDULED,
    PROCESSING,
    SENT,
    DELIVERED,
    RETRY_WAIT,
    UNKNOWN,
    FAILED_PERMANENTLY,
    DEFERRED_TO_NEXT_ELIGIBLE_DAY,
    CANCELLED
}
