package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * CMP-260910-1558: 確定済み（CONFIRMED）消化レコード 1 件。
 *
 * <p>割当の後始末のために {@code BUDGET_ADMIN} へだけ返す（個人別の時給・金額を含むため）。</p>
 */
public record ConfirmedConsumptionItem(

        @JsonProperty("id")
        Long id,

        @JsonProperty("shift_id")
        Long shiftId,

        @JsonProperty("slot_id")
        Long slotId,

        @JsonProperty("user_id")
        Long userId,

        @JsonProperty("hours")
        BigDecimal hours,

        @JsonProperty("hourly_rate_snapshot")
        BigDecimal hourlyRateSnapshot,

        @JsonProperty("amount")
        BigDecimal amount,

        @JsonProperty("currency")
        String currency,

        @JsonProperty("recorded_at")
        LocalDateTime recordedAt,

        @JsonProperty("confirmed_at")
        LocalDateTime confirmedAt
) {

    /** Entity から変換する。 */
    public static ConfirmedConsumptionItem from(ShiftBudgetConsumptionEntity entity) {
        return new ConfirmedConsumptionItem(
                entity.getId(),
                entity.getShiftId(),
                entity.getSlotId(),
                entity.getUserId(),
                entity.getHours(),
                entity.getHourlyRateSnapshot(),
                entity.getAmount(),
                entity.getCurrency(),
                entity.getRecordedAt(),
                entity.getConfirmedAt());
    }
}
