package com.mannschaft.app.common;

import com.mannschaft.app.facility.api.FacilityHolidayQueryApi;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HolidayServiceTest {
    @Test
    void 互換入口は両方の判定を公開窓口へ委譲する() {
        FacilityHolidayQueryApi api = mock(FacilityHolidayQueryApi.class);
        HolidayService service = new HolidayService(api);
        LocalDate date = LocalDate.of(2026, 1, 1);
        when(api.isSystemHoliday(date)).thenReturn(true);
        when(api.isHoliday(date, "TEAM", 10L)).thenReturn(false);

        assertThat(service.isSystemHoliday(date)).isTrue();
        assertThat(service.isHoliday(date, "TEAM", 10L)).isFalse();
        verify(api).isSystemHoliday(date);
        verify(api).isHoliday(date, "TEAM", 10L);
    }
}
