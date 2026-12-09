package com.app.eventmanagmentsystem.payload.whatsapp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.*;

import java.util.List;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@JsonIgnoreProperties(ignoreUnknown = true)
public class BotsenseMessageResponse {

    private String object;

    private String id;

    @JsonProperty("message_id")
    private String messageId;

    private java.util.Map<String, Object> data;

    private List<MessageRef> messages;

    private ErrorDetails error;

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MessageRef {
        private String id;
        private String status;

        @JsonProperty("message_status")
        private String messageStatus;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ErrorDetails {
        private String message;
        private String type;
        private String code;
        private String param;

        @JsonProperty("error_subcode")
        private Integer errorSubcode;

        @JsonProperty("error_data")
        private java.util.Map<String, Object> errorData;

        @JsonProperty("error_user_title")
        private String errorUserTitle;

        @JsonProperty("error_user_msg")
        private String errorUserMsg;

        @JsonProperty("fbtrace_id")
        private String fbtraceId;

        private Integer httpStatus;

        public ErrorDetails(String message, String type, Integer httpStatus, String code) {
            this.message = message;
            this.type = type;
            this.httpStatus = httpStatus;
            this.code = code;
        }

        public ErrorDetails(String message, String type, Integer httpStatus) {
            this(message, type, httpStatus, null);
        }

        public String resolveDetailedMessage() {
            String base = (message != null && !message.isBlank()) ? message.trim() : "";
            String details = null;
            if (errorData != null && errorData.get("details") != null) {
                String d = errorData.get("details").toString().trim();
                if (!d.isEmpty())
                    details = d;
            }
            if (details == null && errorUserMsg != null && !errorUserMsg.isBlank()) {
                details = errorUserMsg.trim();
            }
            if (details != null && !base.contains(details)) {
                return base.isEmpty() ? details : (base + " — " + details);
            }
            return base;
        }
    }

    public String resolveMessageId() {
        if (messages != null && !messages.isEmpty() && messages.get(0).getId() != null) {
            return messages.get(0).getId();
        }
        if (id != null && !id.isBlank()) {
            return id;
        }
        if (messageId != null && !messageId.isBlank()) {
            return messageId;
        }
        if (data != null) {
            for (String key : List.of("id", "message_id", "messageId", "wamid")) {
                Object v = data.get(key);
                if (v != null && !v.toString().isBlank()) {
                    return v.toString();
                }
            }
        }
        return null;
    }
}
