-- ============================================================================
-- V21: Worker Isolation, Atomic Lease Claiming & Performance Indexes
-- Additive, backward-compatible migration preserving all existing data.
-- ============================================================================

-- 1. Email Outbox atomic worker leasing & safe recovery
ALTER TABLE email_outbox
    ADD COLUMN processing_lease_until DATETIME(6) NULL,
    ADD COLUMN updated_at DATETIME(6) NULL;

CREATE INDEX idx_eo_status_lease ON email_outbox (status, processing_lease_until);

-- 2. Automated Schedule concurrency lease & checkpointed cursor tracking
ALTER TABLE whatsapp_event_schedules
    ADD COLUMN processing_lease_until DATETIME(6) NULL,
    ADD COLUMN last_processed_sequence BIGINT NULL,
    ADD COLUMN eligible_recipients_count INT NOT NULL DEFAULT 0;

CREATE INDEX idx_wes_lease ON whatsapp_event_schedules (enabled, processing_lease_until);

-- 3. Bulk Campaign async expansion tracking & checkpointed cursor
ALTER TABLE whatsapp_campaigns
    ADD COLUMN expand_completed BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN last_processed_sequence BIGINT NULL,
    ADD COLUMN processing_lease_until DATETIME(6) NULL;

-- 4. Justified composite indexes for keyset eligibility scans, due outbox queries & dashboard counts
CREATE INDEX idx_ep_event_status_seq ON event_passes (event_id, status, sequence_number);
CREATE INDEX idx_ep_status_id ON event_passes (status, id);
CREATE INDEX idx_wo_status_next_created ON whatsapp_outbox (status, next_retry_at, created_at);
CREATE INDEX idx_wcd_due_sched ON whatsapp_campaign_deliveries (status, scheduled_at, created_at);
CREATE INDEX idx_wcd_due_retry ON whatsapp_campaign_deliveries (status, next_retry_at, created_at);
CREATE INDEX idx_wcd_event_att_type ON whatsapp_campaign_deliveries (event_id, attendee_id, campaign_type);
CREATE INDEX idx_events_status_starts ON events (status, starts_at);
