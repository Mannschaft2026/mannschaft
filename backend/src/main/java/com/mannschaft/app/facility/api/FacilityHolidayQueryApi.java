package com.mannschaft.app.facility.api;

import com.mannschaft.app.facility.service.HolidayQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDate;

/** 施設所有の祝日判定窓口。 */
@Component
@RequiredArgsConstructor
public final class FacilityHolidayQueryApi {
    private final HolidayQueryService holidayQueryService;

    public boolean isSystemHoliday(LocalDate date) {
        return holidayQueryService.isSystemHoliday(date);
    }

    public boolean isHoliday(LocalDate date, String scopeType, Long scopeId) {
        return holidayQueryService.isHoliday(date, scopeType, scopeId);
    }
}
