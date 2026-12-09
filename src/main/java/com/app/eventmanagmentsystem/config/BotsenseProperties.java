package com.app.eventmanagmentsystem.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@ConfigurationProperties(prefix = "app.botsense")
@Getter
@Setter
public class BotsenseProperties {

    /**
     * Botsense API Base URL
     * Default: https://app.botsense.io/api/v1
     */
    private String baseUrl = "https://app.botsense.io/api/v1";

    /**
     * Bearer API Key provided by Botsense
     */
    private String apiKey = "";

    /**
     * UUID from_number_id for Renaissance University
     * Confirmed: f401f874-6837-4091-b6a9-76d5c8031b21
     */
    private String fromNumberId = "f401f874-6837-4091-b6a9-76d5c8031b21";

    /**
     * WABA ID: 1627238105458579
     */
    private String wabaId = "1627238105458579";

    /**
     * Sender phone number: 919039035431
     */
    private String senderPhoneNumber = "919039035431";

    /**
     * Connection timeout in milliseconds
     */
    private int connectTimeoutMs = 10000;

    /**
     * Read timeout in milliseconds
     */
    private int readTimeoutMs = 15000;

    /**
     * Public base URL for media assets accessible by Botsense / WhatsApp
     * Canonical default: https://events.renaissance.ac.in
     */
    private String mediaPublicBaseUrl = "https://events.renaissance.ac.in";

    /**
     * Optional explicit environment/property override for pass activation template name.
     * When non-blank, overrides DB settings (configSource=ENV_OVERRIDE).
     * When blank, WhatsAppNotificationSettings DB table is authoritative (default: rcf_activation_01).
     */
    private String passActivationTemplateName = "";

    /**
     * Pass activation template language (used for initial seeding or ENV_OVERRIDE).
     */
    private String passActivationTemplateLanguage = "en";

    /**
     * Explicit header type override for pass activation template:
     * AUTO (default - inspect live template schema), IMAGE, NONE, TEXT, DOCUMENT, VIDEO.
     */
    private String passActivationHeaderType = "AUTO";

    /**
     * Monotonic configuration version tag included in WhatsApp dispatch diagnostics.
     */
    private String templateConfigVersion = "v2";

    /**
     * Approved WhatsApp IMAGE-header template name for participation certificate delivery.
     */
    private String certificateTemplateName = "";

    /**
     * Approved certificate template language code.
     */
    private String certificateTemplateLanguage = "en";
}
