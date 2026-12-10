package com.app.eventmanagmentsystem.service;

import com.app.eventmanagmentsystem.config.BotsenseProperties;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageRequest;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseMessageResponse;
import com.app.eventmanagmentsystem.payload.whatsapp.BotsenseTemplateItem;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;
import java.util.*;

@Slf4j
@Service
public class BotsenseApiClient {

    private final BotsenseProperties properties;
    private final ObjectMapper objectMapper;
    private volatile RestTemplate sharedRestTemplate;
    private volatile int cachedConnectTimeoutMs = -1;
    private volatile int cachedReadTimeoutMs = -1;
    private volatile List<BotsenseTemplateItem> cachedTemplates;
    private volatile long cachedTemplatesExpiresAtMs = 0L;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.app.eventmanagmentsystem.config.BackgroundProcessingProperties workerProperties;

    @org.springframework.beans.factory.annotation.Autowired
    public BotsenseApiClient(BotsenseProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
    }

    public BotsenseApiClient(BotsenseProperties properties) {
        this(properties, new ObjectMapper());
    }

    public ObjectMapper getObjectMapper() {
        return objectMapper;
    }

    private RestTemplate getRestTemplate() {
        int conn = properties.getConnectTimeoutMs();
        int read = properties.getReadTimeoutMs();
        RestTemplate existing = sharedRestTemplate;
        if (existing != null && cachedConnectTimeoutMs == conn && cachedReadTimeoutMs == read) {
            return existing;
        }
        synchronized (this) {
            if (sharedRestTemplate != null && cachedConnectTimeoutMs == conn && cachedReadTimeoutMs == read) {
                return sharedRestTemplate;
            }
            SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
            factory.setConnectTimeout(conn);
            factory.setReadTimeout(read);
            sharedRestTemplate = new RestTemplate(factory);
            cachedConnectTimeoutMs = conn;
            cachedReadTimeoutMs = read;
            return sharedRestTemplate;
        }
    }

    private HttpHeaders createHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("Authorization", "Bearer " + properties.getApiKey());
        headers.set("Accept", "application/json");
        return headers;
    }

    public boolean isConfigured() {
        return properties.getApiKey() != null && !properties.getApiKey().isBlank()
                && properties.getFromNumberId() != null && !properties.getFromNumberId().isBlank();
    }

    /**
     * GET /v1/account/numbers
     * Tests connectivity and retrieves connected numbers.
     */
    public List<Map<String, Object>> getAccountNumbers() {
        if (!isConfigured()) {
            throw new IllegalStateException("Botsense API credentials not configured.");
        }

        String url = properties.getBaseUrl() + "/account/numbers";
        HttpHeaders headers = createHeaders();
        HttpEntity<?> entity = new HttpEntity<>(headers);

        try {
            ResponseEntity<Map<String, Object>> response = getRestTemplate().exchange(
                    url,
                    HttpMethod.GET,
                    entity,
                    new ParameterizedTypeReference<>() {}
            );

            if (response.getBody() != null && response.getBody().get("data") instanceof List) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> data = (List<Map<String, Object>>) response.getBody().get("data");
                return data;
            }
            return Collections.emptyList();
        } catch (Exception e) {
            log.error("Botsense getAccountNumbers error: {}", e.getMessage());
            throw new RuntimeException("Failed to reach Botsense API: " + e.getMessage(), e);
        }
    }

    /**
     * GET /v1/templates (with configurable short-TTL cache so high-throughput dispatches
     * do not hit external /templates API on every message).
     */
    public List<BotsenseTemplateItem> listTemplates() {
        if (!isConfigured()) {
            return Collections.emptyList();
        }
        long ttlSec = workerProperties != null && workerProperties.getBotsense() != null
                ? workerProperties.getBotsense().getTemplateCacheTtlSeconds()
                : 120L;
        long nowMs = System.currentTimeMillis();
        List<BotsenseTemplateItem> cached = cachedTemplates;
        if (ttlSec > 0 && cached != null && nowMs < cachedTemplatesExpiresAtMs) {
            return cached;
        }

        String url = properties.getBaseUrl() + "/templates";
        HttpHeaders headers = createHeaders();
        HttpEntity<?> entity = new HttpEntity<>(headers);

        try {
            ResponseEntity<Map<String, Object>> response = getRestTemplate().exchange(
                    url,
                    HttpMethod.GET,
                    entity,
                    new ParameterizedTypeReference<>() {}
            );

            List<BotsenseTemplateItem> templates = new ArrayList<>();
            if (response.getBody() != null && response.getBody().get("data") instanceof List) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> dataList = (List<Map<String, Object>>) response.getBody().get("data");
                for (Map<String, Object> map : dataList) {
                    templates.add(mapToTemplate(map));
                }
            }
            if (ttlSec > 0 && !templates.isEmpty()) {
                this.cachedTemplates = Collections.unmodifiableList(templates);
                this.cachedTemplatesExpiresAtMs = System.currentTimeMillis() + (ttlSec * 1000L);
            }
            return templates;
        } catch (Exception e) {
            log.error("Botsense listTemplates error: {}", e.getMessage());
            return cached != null ? cached : Collections.emptyList();
        }
    }

    public void invalidateTemplateCache() {
        this.cachedTemplates = null;
        this.cachedTemplatesExpiresAtMs = 0L;
    }

    @SuppressWarnings("unchecked")
    private BotsenseTemplateItem mapToTemplate(Map<String, Object> map) {
        Object rawTemplateType = firstNonNull(map, "template_type", "templateType", "type");
        Object rawHeaderType = firstNonNull(map, "header_type", "headerType", "header_format", "headerFormat", "media_type", "mediaType");
        Object rawParamFormat = firstNonNull(map, "parameter_format", "parameterFormat");

        Object rawHeaderObj = firstNonNull(map, "header", "header_text", "headerText");
        String headerText = null;
        if (rawHeaderObj instanceof Map) {
            Map<String, Object> headerMap = (Map<String, Object>) rawHeaderObj;
            Object nestedType = firstNonNull(headerMap, "format", "type", "header_type", "headerType", "sub_type");
            if (rawHeaderType == null && nestedType != null) {
                rawHeaderType = nestedType;
            }
            Object nestedText = firstNonNull(headerMap, "text", "header_text", "headerText");
            if (nestedText != null) {
                headerText = nestedText.toString();
            }
        } else if (rawHeaderObj != null) {
            headerText = rawHeaderObj.toString();
        }

        if (rawHeaderType == null) {
            if (rawTemplateType != null) {
                String tt = rawTemplateType.toString().trim().toUpperCase();
                if ("DOCUMENT".equals(tt) || "VIDEO".equals(tt) || "IMAGE".equals(tt)) {
                    rawHeaderType = tt;
                }
            }
            if (rawHeaderType == null) {
                Object mediaUrl = firstNonNull(map, "header_handle", "headerHandle", "header_url", "headerUrl",
                        "media_url", "mediaUrl", "header_image", "headerImage", "header_media", "headerMedia");
                if (mediaUrl != null) {
                    String s = mediaUrl.toString().toLowerCase();
                    rawHeaderType = s.endsWith(".pdf") ? "DOCUMENT" : "IMAGE";
                } else if (map.get("example") instanceof Map<?, ?> topExample && topExample.get("header_handle") != null) {
                    rawHeaderType = "IMAGE";
                }
            }
        }

        Object rawLangObj = map.get("language");
        String language = null;
        if (rawLangObj instanceof Map) {
            Object codeObj = ((Map<String, Object>) rawLangObj).get("code");
            language = codeObj != null ? codeObj.toString() : null;
        } else if (rawLangObj != null) {
            language = rawLangObj.toString();
        }

        Object rawBodyObj = firstNonNull(map, "body", "body_text", "bodyText");
        String bodyText = null;
        if (rawBodyObj instanceof Map) {
            Object nestedBody = ((Map<String, Object>) rawBodyObj).get("text");
            bodyText = nestedBody != null ? nestedBody.toString() : null;
        } else if (rawBodyObj != null) {
            bodyText = rawBodyObj.toString();
        }

        return BotsenseTemplateItem.builder()
                .id(map.get("id") != null ? map.get("id").toString() : null)
                .name(map.get("name") != null ? map.get("name").toString() : null)
                .category(map.get("category") != null ? map.get("category").toString() : null)
                .language(language)
                .status(map.get("status") != null ? map.get("status").toString() : null)
                .templateType(rawTemplateType != null ? rawTemplateType.toString() : null)
                .body(bodyText)
                .header(headerText)
                .headerType(rawHeaderType != null ? rawHeaderType.toString() : null)
                .parameterFormat(rawParamFormat != null ? rawParamFormat.toString() : null)
                .footer(map.get("footer") != null ? map.get("footer").toString() : null)
                .buttons(map.get("buttons") instanceof List ? (List<Map<String, Object>>) map.get("buttons") : null)
                .components(map.get("components") instanceof List ? (List<Map<String, Object>>) map.get("components") : null)
                .rawTemplateData(map)
                .build();
    }

    private Object firstNonNull(Map<String, Object> map, String... keys) {
        if (map == null || keys == null) return null;
        for (String key : keys) {
            Object val = map.get(key);
            if (val != null) {
                return val;
            }
        }
        return null;
    }

    /**
     * Send Authentication OTP Template (template name e.g. "rcf")
     * Body variable {{1}} = code, with copy code button
     */
    public BotsenseMessageResponse sendOtpTemplate(String to, String code, String templateName, String language) {
        String cleanPhone = formatPhoneNumber(to);
        String lang = (language != null && !language.isBlank()) ? language : "en";
        String tpl = (templateName != null && !templateName.isBlank()) ? templateName : "rcf";

        BotsenseMessageRequest.Component bodyComponent = BotsenseMessageRequest.Component.builder()
                .type("body")
                .parameters(List.of(
                        BotsenseMessageRequest.Parameter.builder()
                                .type("text")
                                .text(code)
                                .build()
                ))
                .build();

        BotsenseMessageRequest.Component buttonComponent = BotsenseMessageRequest.Component.builder()
                .type("button")
                .subType("url")
                .index(0)
                .parameters(List.of(
                        BotsenseMessageRequest.Parameter.builder()
                                .type("text")
                                .text(code)
                                .build()
                ))
                .build();

        BotsenseMessageRequest request = BotsenseMessageRequest.builder()
                .to(cleanPhone)
                .fromNumberId(properties.getFromNumberId())
                .type("template")
                .template(BotsenseMessageRequest.TemplateContent.builder()
                        .name(tpl)
                        .language(lang)
                        .components(List.of(bodyComponent, buttonComponent))
                        .build())
                .build();

        return sendRawMessage(request);
    }

    /**
     * Send arbitrary Template Message
     */
    public BotsenseMessageResponse sendTemplateMessage(String to, String templateName, String language,
                                                       List<BotsenseMessageRequest.Component> components) {
        String cleanPhone = formatPhoneNumber(to);
        String lang = (language != null && !language.isBlank()) ? language : "en";

        BotsenseMessageRequest request = BotsenseMessageRequest.builder()
                .to(cleanPhone)
                .fromNumberId(properties.getFromNumberId())
                .type("template")
                .template(BotsenseMessageRequest.TemplateContent.builder()
                        .name(templateName)
                        .language(lang)
                        .components(components != null && !components.isEmpty() ? components : null)
                        .build())
                .build();

        return sendRawMessage(request);
    }

    /**
     * Send plain text message
     */
    public BotsenseMessageResponse sendTextMessage(String to, String text) {
        String cleanPhone = formatPhoneNumber(to);
        BotsenseMessageRequest request = BotsenseMessageRequest.builder()
                .to(cleanPhone)
                .fromNumberId(properties.getFromNumberId())
                .type("text")
                .text(BotsenseMessageRequest.TextContent.builder().body(text).build())
                .build();

        return sendRawMessage(request);
    }

    /**
     * Send Document Message (Pass PDF)
     */
    public BotsenseMessageResponse sendDocumentMessage(String to, String mediaId, String publicLink,
                                                        String filename, String caption) {
        String cleanPhone = formatPhoneNumber(to);

        BotsenseMessageRequest.DocumentContent doc = BotsenseMessageRequest.DocumentContent.builder()
                .id(parseNumericId(mediaId))
                .link(publicLink)
                .filename(filename != null ? filename : "Event-Pass.pdf")
                .caption(caption != null ? caption : "Your official event pass")
                .build();

        BotsenseMessageRequest request = BotsenseMessageRequest.builder()
                .to(cleanPhone)
                .fromNumberId(properties.getFromNumberId())
                .type("document")
                .document(doc)
                .build();

        return sendRawMessage(request);
    }

    /**
     * Upload binary media (e.g. PDF) to Botsense POST /v1/media
     * Returns media ID
     */
    public String uploadMedia(byte[] fileBytes, String filename, String mimeType) {
        if (!isConfigured()) {
            throw new IllegalStateException("Botsense API is not configured.");
        }

        String url = properties.getBaseUrl() + "/media";
        HttpHeaders headers = createHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);

        MultiValueMap<String, Object> body = new LinkedMultiValueMap<>();
        ByteArrayResource resource = new ByteArrayResource(fileBytes) {
            @Override
            public String getFilename() {
                return filename != null ? filename : "document.pdf";
            }
        };
        HttpHeaders partHeaders = new HttpHeaders();
        if (mimeType != null && !mimeType.isBlank()) {
            partHeaders.setContentType(MediaType.parseMediaType(mimeType));
        }
        HttpEntity<ByteArrayResource> filePart = new HttpEntity<>(resource, partHeaders);
        body.add("file", filePart);

        HttpEntity<MultiValueMap<String, Object>> entity = new HttpEntity<>(body, headers);

        try {
            ResponseEntity<Map<String, Object>> response = getRestTemplate().exchange(
                    url,
                    HttpMethod.POST,
                    entity,
                    new ParameterizedTypeReference<>() {}
            );

            Map<String, Object> respBody = response.getBody();
            if (respBody != null) {
                log.info("Botsense media upload response keys: {}", respBody.keySet());
                String resolved = extractMediaRefFromMap(respBody);
                if (resolved != null) {
                    return resolved;
                }
                Object nestedData = respBody.get("data");
                if (nestedData instanceof Map<?, ?> dataMap) {
                    log.info("Botsense media upload data keys: {}", dataMap.keySet());
                    String nestedResolved = extractMediaRefFromMap(dataMap);
                    if (nestedResolved != null) {
                        return nestedResolved;
                    }
                }
            }
            throw new RuntimeException("Media upload response did not include media ID");
        } catch (Exception e) {
            log.error("Botsense media upload error: {}", e.getMessage());
            throw new RuntimeException("Failed to upload media to Botsense: " + e.getMessage(), e);
        }
    }

    private BotsenseMessageResponse sendRawMessage(BotsenseMessageRequest request) {
        if (!isConfigured()) {
            log.warn("Botsense API key or from_number_id not configured — suppressing outbound message to {}", maskPhone(request.getTo()));
            return BotsenseMessageResponse.builder()
                    .object("error")
                    .error(new BotsenseMessageResponse.ErrorDetails("Botsense API not configured", "CONFIGURATION_ERROR", 500, null))
                    .build();
        }

        String url = properties.getBaseUrl() + "/messages";
        HttpHeaders headers = createHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        HttpEntity<BotsenseMessageRequest> entity = new HttpEntity<>(request, headers);

        try {
            if (log.isInfoEnabled()) {
                String sanitizedPayloadJson = objectMapper.writeValueAsString(sanitizeRequestForLog(request));
                log.info("Botsense outbound [{}] request (sanitized) to {}: {}", request.getType(), maskPhone(request.getTo()), sanitizedPayloadJson);
            }
            ResponseEntity<BotsenseMessageResponse> response = getRestTemplate().exchange(
                    url,
                    HttpMethod.POST,
                    entity,
                    BotsenseMessageResponse.class
            );
            BotsenseMessageResponse body = response.getBody();
            if (log.isInfoEnabled()) {
                String respJson = body != null ? objectMapper.writeValueAsString(body) : "null";
                log.info("Botsense outbound [{}] HTTP {} response for {}: {}",
                        request.getType(), response.getStatusCode().value(), maskPhone(request.getTo()), respJson);
            }
            return body;
        } catch (HttpStatusCodeException e) {
            int statusCode = e.getStatusCode().value();
            String responseBody = e.getResponseBodyAsString();
            log.error("Botsense message send HTTP error [{}] to {}: responseBody={}",
                    statusCode, maskPhone(request.getTo()), responseBody);

            BotsenseMessageResponse errorResponse = null;
            if (responseBody != null && !responseBody.isBlank()) {
                try {
                    errorResponse = objectMapper.readValue(responseBody, BotsenseMessageResponse.class);
                } catch (Exception parseEx) {
                    log.debug("Could not parse Botsense error response as BotsenseMessageResponse: {}", parseEx.getMessage());
                }
            }

            if (errorResponse != null && errorResponse.getError() != null) {
                errorResponse.getError().setHttpStatus(statusCode);
                return errorResponse;
            }

            String errorType = e.getStatusCode().is4xxClientError() ? "CLIENT_ERROR" : "SERVER_ERROR";
            String code = e.getStatusCode().is4xxClientError() ? "BAD_REQUEST" : "SERVER_ERROR";
            return BotsenseMessageResponse.builder()
                    .object("error")
                    .error(new BotsenseMessageResponse.ErrorDetails(
                            responseBody != null && !responseBody.isBlank() ? responseBody : e.getMessage(),
                            errorType,
                            statusCode,
                            code
                    ))
                    .build();
        } catch (ResourceAccessException e) {
            Throwable cause = e.getCause();
            boolean isReadTimeout = false;

            if (cause instanceof java.net.SocketTimeoutException) {
                String causeMsg = cause.getMessage() != null ? cause.getMessage().toLowerCase() : "";
                if (causeMsg.contains("read timed out") || causeMsg.contains("read timeout")) {
                    isReadTimeout = true;
                }
            }
            if (!isReadTimeout && e.getMessage() != null) {
                String topMsg = e.getMessage().toLowerCase();
                if (topMsg.contains("read timed out") || topMsg.contains("read timeout")) {
                    isReadTimeout = true;
                }
            }

            if (isReadTimeout) {
                log.error("Botsense Read timed out waiting for response from {}: {}", maskPhone(request.getTo()), e.getMessage());
                return BotsenseMessageResponse.builder()
                        .object("error")
                        .error(new BotsenseMessageResponse.ErrorDetails(
                                "Read timed out waiting for Botsense response",
                                "READ_TIMEOUT",
                                504,
                                "READ_TIMEOUT"
                        ))
                        .build();
            } else {
                log.error("Botsense connection failure before transmission to {}: {}", maskPhone(request.getTo()), e.getMessage());
                return BotsenseMessageResponse.builder()
                        .object("error")
                        .error(new BotsenseMessageResponse.ErrorDetails(
                                "Connection failure before transmission: " + e.getMessage(),
                                "CONNECT_FAILURE",
                                503,
                                "CONNECT_FAILURE"
                        ))
                        .build();
            }
        } catch (Exception e) {
            log.error("Botsense message send error to {}: {}", request.getTo(), e.getMessage());
            return BotsenseMessageResponse.builder()
                    .object("error")
                    .error(new BotsenseMessageResponse.ErrorDetails(e.getMessage(), "UNEXPECTED_ERROR", 500, "INTERNAL_ERROR"))
                    .build();
        }
    }

    public record ProviderMessageInspection(
            boolean apiConfigured,
            Integer httpStatus,
            String providerStatus,
            String failureCode,
            String failureReason,
            Map<String, Object> rawBody,
            String lookupError
    ) {}

    /**
     * GET /v1/messages/{messageId}
     * Inspects live delivery status and failure reason of an outbound Botsense message without resending.
     */
    public ProviderMessageInspection inspectMessageStatus(String providerMessageId) {
        if (!isConfigured()) {
            return new ProviderMessageInspection(false, null, null, null, null, null,
                    "Botsense API credentials are not configured on this server.");
        }
        if (providerMessageId == null || providerMessageId.isBlank()) {
            return new ProviderMessageInspection(true, null, null, null, null, null,
                    "Provider message ID is required.");
        }

        String trimmedId = providerMessageId.trim();
        String url = properties.getBaseUrl() + "/messages/" + trimmedId;
        HttpHeaders headers = createHeaders();
        HttpEntity<?> entity = new HttpEntity<>(headers);

        try {
            ResponseEntity<Map<String, Object>> response = getRestTemplate().exchange(
                    url,
                    HttpMethod.GET,
                    entity,
                    new ParameterizedTypeReference<>() {}
            );
            Map<String, Object> body = response.getBody();
            String status = extractProviderStatus(body);
            String[] err = extractProviderFailure(body);
            return new ProviderMessageInspection(
                    true,
                    response.getStatusCode().value(),
                    status,
                    err[0],
                    err[1],
                    body,
                    null
            );
        } catch (HttpStatusCodeException e) {
            String respBodyStr = e.getResponseBodyAsString();
            Map<String, Object> parsedBody = null;
            if (respBodyStr != null && !respBodyStr.isBlank()) {
                try {
                    parsedBody = objectMapper.readValue(respBodyStr, new com.fasterxml.jackson.core.type.TypeReference<>() {});
                } catch (Exception ignored) {}
            }
            String status = extractProviderStatus(parsedBody);
            String[] err = extractProviderFailure(parsedBody);
            log.warn("Botsense inspectMessageStatus HTTP {} for {}: {}", e.getStatusCode().value(), trimmedId, respBodyStr);
            return new ProviderMessageInspection(
                    true,
                    e.getStatusCode().value(),
                    status,
                    err[0],
                    err[1],
                    parsedBody,
                    respBodyStr != null && !respBodyStr.isBlank() ? respBodyStr : e.getMessage()
            );
        } catch (Exception e) {
            log.warn("Botsense inspectMessageStatus error for {}: {}", trimmedId, e.getMessage());
            return new ProviderMessageInspection(true, null, null, null, null, null, e.getMessage());
        }
    }

    /**
     * GET /v1/messages/{messageId}
     * Checks status of an individual WhatsApp message if provider supports it.
     */
    public Optional<Map<String, Object>> checkMessageStatus(String providerMessageId) {
        ProviderMessageInspection inspection = inspectMessageStatus(providerMessageId);
        return inspection.lookupError() == null ? Optional.ofNullable(inspection.rawBody()) : Optional.empty();
    }

    private String extractProviderStatus(Map<String, Object> body) {
        if (body == null || body.isEmpty()) return null;
        for (String key : List.of("status", "delivery_status", "deliveryStatus", "message_status", "messageStatus", "state")) {
            Object v = body.get(key);
            if (v != null && !v.toString().isBlank()) {
                return v.toString().trim().toUpperCase();
            }
        }
        Object dataObj = body.get("data");
        if (dataObj instanceof Map<?, ?> dataMap) {
            for (String key : List.of("status", "delivery_status", "deliveryStatus", "message_status", "messageStatus", "state")) {
                Object v = dataMap.get(key);
                if (v != null && !v.toString().isBlank()) {
                    return v.toString().trim().toUpperCase();
                }
            }
        }
        Object msgsObj = body.get("messages");
        if (msgsObj instanceof List<?> list && !list.isEmpty() && list.get(0) instanceof Map<?, ?> first) {
            for (String key : List.of("status", "message_status", "delivery_status")) {
                Object v = first.get(key);
                if (v != null && !v.toString().isBlank()) {
                    return v.toString().trim().toUpperCase();
                }
            }
        }
        return null;
    }

    private String[] extractProviderFailure(Map<String, Object> body) {
        if (body == null || body.isEmpty()) return new String[]{null, null};
        String code = null;
        String reason = null;

        Object errObj = body.get("error");
        if (errObj instanceof Map<?, ?> errMap) {
            Object c = errMap.get("code");
            if (c != null) code = c.toString().trim();
            Object m = errMap.get("message") != null ? errMap.get("message") : errMap.get("title");
            if (m != null) reason = m.toString().trim();
            Object ed = errMap.get("error_data");
            if (ed instanceof Map<?, ?> edMap && edMap.get("details") != null) {
                String details = edMap.get("details").toString().trim();
                reason = reason != null ? reason + " | " + details : details;
            }
        } else if (errObj != null && !errObj.toString().isBlank()) {
            reason = errObj.toString().trim();
        }

        if (reason == null && body.get("errors") instanceof List<?> errList && !errList.isEmpty()
                && errList.get(0) instanceof Map<?, ?> firstErr) {
            Object c = firstErr.get("code");
            if (c != null) code = c.toString().trim();
            Object title = firstErr.get("title");
            Object msg = firstErr.get("message");
            Object ed = firstErr.get("error_data");
            StringBuilder sb = new StringBuilder();
            if (title != null) sb.append(title);
            if (msg != null && !msg.toString().equals(String.valueOf(title))) {
                if (!sb.isEmpty()) sb.append(": ");
                sb.append(msg);
            }
            if (ed instanceof Map<?, ?> edMap && edMap.get("details") != null) {
                if (!sb.isEmpty()) sb.append(" | ");
                sb.append(edMap.get("details"));
            }
            if (!sb.isEmpty()) reason = sb.toString();
        }

        for (String key : List.of("failure_reason", "failureReason", "error_message", "errorMessage", "reason")) {
            if (reason == null && body.get(key) != null && !body.get(key).toString().isBlank()) {
                reason = body.get(key).toString().trim();
            }
        }
        if (code == null && body.get("error_code") != null) {
            code = body.get("error_code").toString().trim();
        }

        Object dataObj = body.get("data");
        if ((code == null || reason == null) && dataObj instanceof Map<?, ?> dataMap) {
            Map<String, Object> nested = new LinkedHashMap<>();
            dataMap.forEach((k, v) -> {
                if (k != null) nested.put(k.toString(), v);
            });
            String[] nestedErr = extractProviderFailure(nested);
            if (code == null) code = nestedErr[0];
            if (reason == null) reason = nestedErr[1];
        }
        return new String[]{code, reason};
    }

    /**
     * GET /v1/messages?to={recipientMobile}
     * Queries recent outgoing messages for recipient if provider supports it.
     */
    public Optional<Map<String, Object>> checkMessageByRecipient(String recipientMobile) {
        if (!isConfigured() || recipientMobile == null || recipientMobile.isBlank()) {
            return Optional.empty();
        }

        String url = properties.getBaseUrl() + "/messages?to=" + formatPhoneNumber(recipientMobile);
        HttpHeaders headers = createHeaders();
        HttpEntity<?> entity = new HttpEntity<>(headers);

        try {
            ResponseEntity<Map<String, Object>> response = getRestTemplate().exchange(
                    url,
                    HttpMethod.GET,
                    entity,
                    new ParameterizedTypeReference<>() {}
            );
            return Optional.ofNullable(response.getBody());
        } catch (Exception e) {
            log.debug("Botsense checkMessageByRecipient error for {}: {}", maskPhone(recipientMobile), e.getMessage());
            return Optional.empty();
        }
    }

    public static String formatPhoneNumber(String phone) {
        if (phone == null) return "";
        String digits = phone.replaceAll("[^0-9]", "");
        // If 10 digits without country code, default to India +91
        if (digits.length() == 10) {
            return "+91" + digits;
        }
        if (!digits.startsWith("+")) {
            return "+" + digits;
        }
        return digits;
    }

    public static String maskPhone(String phone) {
        if (phone == null || phone.length() < 6) return "****";
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 3);
    }

    /**
     * Produces a redacted log-safe representation of an outbound Botsense request:
     * keeps serialized template structure (template name, language, component types,
     * parameter types/names/counts, and token-free image path) while redacting
     * complete recipient numbers, OTPs, text PII, and query tokens.
     */
    public Map<String, Object> sanitizeRequestForLog(BotsenseMessageRequest request) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (request == null) return out;
        out.put("to", maskPhone(request.getTo()));
        out.put("type", request.getType());
        if (request.getFromNumberId() != null) {
            out.put("from_number_id", request.getFromNumberId());
        }
        if (request.getTemplate() != null) {
            BotsenseMessageRequest.TemplateContent tpl = request.getTemplate();
            Map<String, Object> tplMap = new LinkedHashMap<>();
            tplMap.put("name", tpl.getName());
            tplMap.put("language", tpl.getLanguage());
            if (tpl.getComponents() != null) {
                List<Map<String, Object>> compList = new ArrayList<>();
                for (BotsenseMessageRequest.Component comp : tpl.getComponents()) {
                    Map<String, Object> compMap = new LinkedHashMap<>();
                    compMap.put("type", comp.getType());
                    if (comp.getSubType() != null) compMap.put("sub_type", comp.getSubType());
                    if (comp.getIndex() != null) compMap.put("index", comp.getIndex());
                    if (comp.getParameters() != null) {
                        List<Map<String, Object>> paramList = new ArrayList<>();
                        for (BotsenseMessageRequest.Parameter p : comp.getParameters()) {
                            Map<String, Object> pMap = new LinkedHashMap<>();
                            pMap.put("type", p.getType());
                            if (p.getParameterName() != null) pMap.put("parameter_name", p.getParameterName());
                            if (p.getText() != null) {
                                pMap.put("text", "<redacted:len=" + p.getText().length() + ">");
                            }
                            if (p.getImage() != null) {
                                Map<String, Object> mediaMap = new LinkedHashMap<>();
                                if (p.getImage().getId() != null) mediaMap.put("id", p.getImage().getId());
                                if (p.getImage().getLink() != null) mediaMap.put("link", sanitizeUrlForLog(p.getImage().getLink()));
                                pMap.put("image", mediaMap);
                            }
                            if (p.getVideo() != null) {
                                Map<String, Object> mediaMap = new LinkedHashMap<>();
                                if (p.getVideo().getId() != null) mediaMap.put("id", p.getVideo().getId());
                                if (p.getVideo().getLink() != null) mediaMap.put("link", sanitizeUrlForLog(p.getVideo().getLink()));
                                pMap.put("video", mediaMap);
                            }
                            if (p.getDocument() != null) {
                                Map<String, Object> docMap = new LinkedHashMap<>();
                                if (p.getDocument().getId() != null) docMap.put("id", p.getDocument().getId());
                                if (p.getDocument().getLink() != null) docMap.put("link", sanitizeUrlForLog(p.getDocument().getLink()));
                                if (p.getDocument().getFilename() != null) docMap.put("filename", p.getDocument().getFilename());
                                pMap.put("document", docMap);
                            }
                            paramList.add(pMap);
                        }
                        compMap.put("parameters", paramList);
                    }
                    compList.add(compMap);
                }
                tplMap.put("components", compList);
            }
            out.put("template", tplMap);
        }
        return out;
    }

    public static Long parseNumericId(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (!trimmed.matches("\\d+")) {
            return null;
        }
        try {
            return Long.parseLong(trimmed);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String extractMediaRefFromMap(Map<?, ?> map) {
        for (String numericKey : List.of("meta_media_id", "metaMediaId", "media_id", "mediaId", "fb_media_id")) {
            Object v = map.get(numericKey);
            if (v != null && parseNumericId(v.toString()) != null) {
                return v.toString().trim();
            }
        }
        for (String urlKey : List.of("url", "media_url", "mediaUrl", "public_url", "publicUrl", "link")) {
            Object v = map.get(urlKey);
            if (v != null && v.toString().trim().toLowerCase().startsWith("https://")) {
                return v.toString().trim();
            }
        }
        Object idVal = map.get("id");
        return idVal != null ? idVal.toString().trim() : null;
    }

    public static String sanitizeUrlForLog(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "";
        int qIdx = rawUrl.indexOf('?');
        String withoutQuery = qIdx >= 0 ? rawUrl.substring(0, qIdx) : rawUrl;
        int fIdx = withoutQuery.indexOf('#');
        return fIdx >= 0 ? withoutQuery.substring(0, fIdx) : withoutQuery;
    }
}
