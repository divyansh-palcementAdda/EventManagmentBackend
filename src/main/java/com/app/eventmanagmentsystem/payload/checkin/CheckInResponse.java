package com.app.eventmanagmentsystem.payload.checkin;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Getter;
import lombok.extern.jackson.Jacksonized;

import java.time.Instant;
import java.util.UUID;

@Getter
@Builder(toBuilder = true)
@Jacksonized
@JsonInclude(JsonInclude.Include.NON_NULL)
public class CheckInResponse {

    private final UUID checkInId;
    private final UUID passId;
    private final String passNumber;
    private final String category;
    private final UUID attendeeId;
    private final String attendeeName;
    private final String attendeeEmail;
    private final UUID eventId;
    private final String eventName;
    private final UUID eventDayId;
    private final Integer dayNumber;
    private final String eventDate;
    private final String eventDayLabel;
    private final Instant checkedInAt;
    private final String checkedInByName;
    private final boolean goodiesProvided;
    private final boolean goodiesAlreadyProvided;
    private final Instant goodiesProvidedAt;
    private final String goodiesProvidedById;
    private final String goodiesProvidedByName;
    private final String idempotencyKey;
    private final String status; // CHECKED_IN
    private final String message;
    private final boolean replayed;
}
