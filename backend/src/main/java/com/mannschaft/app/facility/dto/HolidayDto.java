package com.mannschaft.app.facility.dto;

import java.time.LocalDate;

/** 施設所有の祝日情報。 */
public record HolidayDto(Long id, String scopeType, Long scopeId, LocalDate holidayDate,
                         String name, String country, Boolean isRecurring) {
}
