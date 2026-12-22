package com.mannschaft.app.common;

import com.mannschaft.app.common.annotation.TransitionalBridge;
import com.mannschaft.app.facility.api.FacilityHolidayQueryApi;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;

/** 施設所有の祝日判定への互換入口。 */
@Service
@RequiredArgsConstructor
@TransitionalBridge(reason = "既存の施設料金計算の呼出を維持するため", removalLane = "L5")
public class HolidayService {
    private final FacilityHolidayQueryApi facilityHolidayQueryApi;

    public boolean isSystemHoliday(LocalDate date) {
        return facilityHolidayQueryApi.isSystemHoliday(date);
    }

    public boolean isHoliday(LocalDate date, String scopeType, Long scopeId) {
        return facilityHolidayQueryApi.isHoliday(date, scopeType, scopeId);
    }
}
