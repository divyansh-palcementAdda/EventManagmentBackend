package com.app.eventmanagmentsystem.payload.checkin;

import lombok.Builder;
import lombok.Getter;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Getter
@Builder
public class EventGoodiesReportResponse {
    private final UUID eventId;
    private final String eventName;
    private final long totalCheckInsAcrossDays;
    private final long totalUniqueAttendeesCheckedIn;
    private final long uniqueAttendeesWithGoodies;
    private final long uniqueAttendeesWithoutGoodies;
    private final List<GoodiesIssuanceItem> issuances;

    @Getter
    @Builder
    public static class GoodiesIssuanceItem {
        private final UUID issuanceId;
        private final UUID attendeeId;
        private final String attendeeName;
        private final String attendeeEmail;
        private final String attendeeMobile;
        private final UUID passId;
        private final String passNumber;
        private final UUID eventDayId;
        private final String eventDayLabel;
        private final Instant issuedAt;
        private final String issuedByName;
    }
}
