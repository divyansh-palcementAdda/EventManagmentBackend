-- Set approved Botsense certificate template name (rcf_checkin_certificate_0812) as default

UPDATE whatsapp_notification_settings
SET certificate_template_name = 'rcf_checkin_certificate_0812',
    updated_at = CURRENT_TIMESTAMP
WHERE certificate_template_name = 'rcf_certificate_01'
   OR certificate_template_name IS NULL
   OR TRIM(certificate_template_name) = '';
