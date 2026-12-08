-- Make post-check-in participation certificate delivery delay configurable via Admin Panel

ALTER TABLE whatsapp_notification_settings
    ADD COLUMN certificate_delay_minutes INT NOT NULL DEFAULT 60;
