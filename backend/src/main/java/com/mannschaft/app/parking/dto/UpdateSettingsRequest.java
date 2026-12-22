package com.mannschaft.app.parking.dto;

import jakarta.validation.constraints.Min;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 駐車場設定更新リクエストDTO。
 */
@Getter
@RequiredArgsConstructor
public class UpdateSettingsRequest {

    @Min(1)
    private final Integer maxSpacesPerUser;

    @Min(0)
    private final Integer maxVisitorReservationsPerDay;

    @Min(1)
    private final Integer visitorReservationMaxDaysAhead;

    private final Boolean visitorReservationRequiresApproval;

    /** 来場者予約のチェックイン・完了を予約者本人にも許可するか（CMP-261209-0440）。省略（null）なら現在値を保つ。 */
    private final Boolean visitorSelfCheckInAllowed;
}
