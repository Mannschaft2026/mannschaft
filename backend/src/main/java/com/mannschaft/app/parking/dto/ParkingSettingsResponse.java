package com.mannschaft.app.parking.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * 駐車場設定レスポンスDTO。
 */
@Getter
@RequiredArgsConstructor
public class ParkingSettingsResponse {

    private final Long id;
    private final String scopeType;
    private final Long scopeId;
    private final Integer maxSpacesPerUser;
    private final Integer maxVisitorReservationsPerDay;
    private final Integer visitorReservationMaxDaysAhead;
    private final Boolean visitorReservationRequiresApproval;
    /** 来場者予約のチェックイン・完了を予約者本人にも許可するか（CMP-261209-0440。未作成時は true）。 */
    private final Boolean visitorSelfCheckInAllowed;
}
