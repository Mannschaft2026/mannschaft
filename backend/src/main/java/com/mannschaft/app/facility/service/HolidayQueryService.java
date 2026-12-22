package com.mannschaft.app.facility.service;

import com.mannschaft.app.facility.dto.HolidayDto;
import com.mannschaft.app.facility.repository.HolidayMasterRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;

/**
 * 祝日判定サービス。祝日マスタを参照して祝日判定を行う。
 * 結果はValkeyキャッシュで高速化する。
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class HolidayQueryService {

    private final HolidayMasterRepository holidayMasterRepository;

    /**
     * 指定日がシステム共通の祝日か判定する。
     */
    @Cacheable(value = "holidays", key = "'system:' + #date")
    public boolean isSystemHoliday(LocalDate date) {
        return holidayMasterRepository.existsByScopeTypeAndScopeIdAndHolidayDate(
                "SYSTEM", 0L, date);
    }

    /**
     * 指定日がシステム共通またはスコープ固有の祝日か判定する。
     */
    @Cacheable(value = "holidays", key = "#scopeType + ':' + #scopeId + ':' + #date")
    public boolean isHoliday(LocalDate date, String scopeType, Long scopeId) {
        return holidayMasterRepository.isHoliday(date, scopeType, scopeId);
    }

    /**
     * 期間内の祝日一覧を取得する。
     */
    public List<HolidayDto> getHolidaysInRange(LocalDate from, LocalDate to,
                                                         String scopeType, Long scopeId) {
        return holidayMasterRepository.findHolidaysInRange(from, to, scopeType, scopeId).stream()
                .map(h -> new HolidayDto(h.getId(), h.getScopeType(), h.getScopeId(), h.getHolidayDate(),
                        h.getName(), h.getCountry(), h.getIsRecurring()))
                .toList();
    }
}
