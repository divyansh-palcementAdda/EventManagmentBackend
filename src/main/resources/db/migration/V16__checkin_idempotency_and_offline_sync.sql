-- ============================================================
-- V16__checkin_idempotency_and_offline_sync.sql
-- Database-backed idempotency protection, offline sync audit metadata,
-- and performance indexes for high-throughput check-in and manifests.
-- ============================================================

CREATE TABLE IF NOT EXISTS checkin_idempotency (
    id               BINARY(16)   NOT NULL,
    idempotency_key  VARCHAR(100) NOT NULL,
    event_id         BINARY(16)   NOT NULL,
    pass_id          BINARY(16)   NULL,
    event_day_id     BINARY(16)   NULL,
    actor_user_id    BINARY(16)   NOT NULL,
    device_id        VARCHAR(120) NULL,
    request_hash     VARCHAR(64)  NOT NULL,
    status           VARCHAR(30)  NOT NULL,
    http_status      INT          NOT NULL DEFAULT 201,
    response_payload TEXT         NULL,
    created_at       DATETIME(6)  NOT NULL,
    completed_at     DATETIME(6)  NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_ci_idem_key (idempotency_key),
    KEY idx_ci_idem_event_pass (event_id, pass_id),
    KEY idx_ci_idem_created (created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

ALTER TABLE check_ins
    ADD COLUMN device_id VARCHAR(120) NULL,
    ADD COLUMN offline_operation_id VARCHAR(100) NULL,
    ADD COLUMN scanned_at DATETIME(6) NULL;

CREATE INDEX idx_ci_event_day_pass ON check_ins (event_id, event_day_id, pass_id);
CREATE INDEX idx_ep_event_updated ON event_passes (event_id, updated_at);
