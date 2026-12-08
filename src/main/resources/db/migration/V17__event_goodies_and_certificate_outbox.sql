-- ============================================================
-- V17: Event-level one-time goodies enforcement & durable
-- 1-hour delayed participation certificate delivery outbox
-- ============================================================

-- 1. Extend WhatsApp notification settings with certificate delivery controls
ALTER TABLE whatsapp_notification_settings
    ADD COLUMN certificate_notification_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    ADD COLUMN certificate_template_name VARCHAR(100) NOT NULL DEFAULT 'rcf_certificate_01',
    ADD COLUMN certificate_template_language VARCHAR(10) NOT NULL DEFAULT 'en';

-- 2. Event-level one-time goodies issuance (max 1 per attendee per event across all days/passes)
CREATE TABLE IF NOT EXISTS event_goodies_issuances (
    id                 BINARY(16)   NOT NULL,
    attendee_id        BINARY(16)   NOT NULL,
    event_id           BINARY(16)   NOT NULL,
    pass_id            BINARY(16)   NULL,
    source_checkin_id  BINARY(16)   NULL,
    goodies_provided   BOOLEAN      NOT NULL DEFAULT TRUE,
    provided_at        DATETIME(6)  NOT NULL,
    provided_by_id     VARCHAR(36)  NULL,
    provided_by_name   VARCHAR(150) NULL,
    created_at         DATETIME(6)  NOT NULL,
    updated_at         DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_egy_attendee_event (attendee_id, event_id),
    KEY idx_egy_event (event_id),
    KEY idx_egy_source_checkin (source_checkin_id),
    CONSTRAINT fk_egy_attendee FOREIGN KEY (attendee_id) REFERENCES attendees (id) ON DELETE CASCADE,
    CONSTRAINT fk_egy_event FOREIGN KEY (event_id) REFERENCES events (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- Safely backfill earliest historical goodies issuance per (attendee_id, event_id)
-- Preserves all historical check_ins records untouched without failing on multi-day duplicates
INSERT IGNORE INTO event_goodies_issuances (
    id, attendee_id, event_id, pass_id, source_checkin_id,
    goodies_provided, provided_at, provided_by_id, provided_by_name, created_at
)
SELECT
    UNHEX(REPLACE(UUID(), '-', '')),
    first_ci.attendee_id,
    first_ci.event_id,
    first_ci.pass_id,
    first_ci.id,
    TRUE,
    COALESCE(first_ci.goodies_provided_at, first_ci.checked_in_at),
    first_ci.goodies_provided_by_id,
    first_ci.goodies_provided_by_name,
    NOW(6)
FROM check_ins first_ci
INNER JOIN (
    SELECT attendee_id, event_id, MIN(COALESCE(goodies_provided_at, checked_in_at)) AS first_at
    FROM check_ins
    WHERE goodies_provided = TRUE AND attendee_id IS NOT NULL
    GROUP BY attendee_id, event_id
) earliest
    ON first_ci.attendee_id = earliest.attendee_id
   AND first_ci.event_id = earliest.event_id
   AND COALESCE(first_ci.goodies_provided_at, first_ci.checked_in_at) = earliest.first_at
WHERE first_ci.goodies_provided = TRUE
  AND first_ci.attendee_id IS NOT NULL;

-- 3. Durable 1-hour delayed certificate generation & independent email/WhatsApp outbox
CREATE TABLE IF NOT EXISTS certificate_delivery_jobs (
    id                           BINARY(16)   NOT NULL,
    event_id                     BINARY(16)   NOT NULL,
    pass_id                      BINARY(16)   NOT NULL,
    attendee_id                  BINARY(16)   NOT NULL,
    checkin_id                   BINARY(16)   NOT NULL,
    attendee_name                VARCHAR(150) NOT NULL,
    recipient_email              VARCHAR(180) NULL,
    recipient_mobile             VARCHAR(25)  NULL,
    pass_number                  VARCHAR(100) NOT NULL,
    event_date_label             VARCHAR(150) NOT NULL,
    checked_in_at                DATETIME(6)  NOT NULL,
    scheduled_at                 DATETIME(6)  NOT NULL,
    overall_status               VARCHAR(30)  NOT NULL DEFAULT 'SCHEDULED',
    cert_generated               BOOLEAN      NOT NULL DEFAULT FALSE,
    cert_pdf_path                VARCHAR(500) NULL,
    cert_png_path                VARCHAR(500) NULL,
    cert_error                   TEXT         NULL,
    email_status                 VARCHAR(30)  NOT NULL DEFAULT 'PENDING',
    email_attempt_count          INT          NOT NULL DEFAULT 0,
    email_sent_at                DATETIME(6)  NULL,
    email_error                  VARCHAR(500) NULL,
    whatsapp_status              VARCHAR(30)  NOT NULL DEFAULT 'PENDING',
    whatsapp_attempt_count       INT          NOT NULL DEFAULT 0,
    whatsapp_provider_message_id VARCHAR(100) NULL,
    whatsapp_media_id            VARCHAR(120) NULL,
    whatsapp_sent_at             DATETIME(6)  NULL,
    whatsapp_error               TEXT         NULL,
    retry_count                  INT          NOT NULL DEFAULT 0,
    max_attempts                 INT          NOT NULL DEFAULT 5,
    next_retry_at                DATETIME(6)  NULL,
    processing_lease_until       DATETIME(6)  NULL,
    idempotency_key              VARCHAR(120) NOT NULL,
    completed_at                 DATETIME(6)  NULL,
    created_at                   DATETIME(6)  NOT NULL,
    updated_at                   DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_cert_attendee_event (attendee_id, event_id),
    UNIQUE KEY uq_cert_idempotency_key (idempotency_key),
    KEY idx_cert_due (overall_status, scheduled_at, next_retry_at),
    KEY idx_cert_lease (overall_status, processing_lease_until),
    KEY idx_cert_event (event_id),
    KEY idx_cert_checkin (checkin_id),
    CONSTRAINT fk_cert_event FOREIGN KEY (event_id) REFERENCES events (id) ON DELETE CASCADE,
    CONSTRAINT fk_cert_attendee FOREIGN KEY (attendee_id) REFERENCES attendees (id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
