package com.app.eventmanagmentsystem.payload.checkin;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.Setter;

import java.util.List;
import java.util.UUID;

@Getter
@Setter
public class BatchSyncCheckInRequest {

    @NotNull
    private UUID eventId;

    private String deviceId;

    @NotEmpty
    @Size(max = 100)
    @Valid
    private List<CheckInRequest> operations;
}
