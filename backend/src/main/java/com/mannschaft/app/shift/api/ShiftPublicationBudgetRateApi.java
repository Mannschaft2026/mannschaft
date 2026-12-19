package com.mannschaft.app.shift.api;

import com.mannschaft.app.shift.dto.HourlyRateResponse;
import com.mannschaft.app.shift.service.ShiftHourlyRateService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** 予約で照合済みの担当者について、公開計上に必要な時給だけを返すシフト所有の窓口。 */
@Component
@RequiredArgsConstructor
public class ShiftPublicationBudgetRateApi {
    private final ShiftHourlyRateService hourlyRates;

    /**
     * 所有TXをPRIMARYに開き、同じチーム・勤務日の有効時給をまとめて読む。
     * 呼び出し元は公開予約で照合された担当者IDだけを渡す。時給がない担当者は結果に含まれない。
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Map<Long, BigDecimal> findEffectiveRates(long teamId, LocalDate date, List<Long> assignedUserIds) {
        if (teamId <= 0) {
            throw new IllegalArgumentException("公開時給照合のチームIDが不正です");
        }
        Objects.requireNonNull(date, "date");
        return hourlyRates.listEffectiveRatesForTeam(teamId, date, List.copyOf(assignedUserIds)).stream()
                .collect(Collectors.toUnmodifiableMap(HourlyRateResponse::getUserId, HourlyRateResponse::getHourlyRate));
    }
}
