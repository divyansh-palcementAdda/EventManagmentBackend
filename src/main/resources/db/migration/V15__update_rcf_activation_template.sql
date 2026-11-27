-- Migration V15: Update pass activation WhatsApp template name to Meta-approved rcf_activation_01
UPDATE whatsapp_notification_settings
SET pass_activation_template_name = 'rcf_activation_01'
WHERE pass_activation_template_name = 'rcf_activation_pass' OR pass_activation_template_name IS NULL;
