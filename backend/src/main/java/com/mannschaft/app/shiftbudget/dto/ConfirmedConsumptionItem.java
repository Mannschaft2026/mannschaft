package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * CMP-260910-1558: 確定済み（CONFIRMED）消化レコード 1 件。
 *
 * <p>割当の後始末のために {@code BUDGET_ADMIN} へだけ返す（個人別の時給・金額を含むため）。</p>
 *
 * <p>{@code recorded_at}・{@code confirmed_at} は「起きた瞬間」なので {@link Instant}（UTC・{@code Z} 付き）で返す
 * （{@code docs/architecture/datetime_policy_utc_instant_vs_wallclock.md}）。Entity の値はサーバー既定ゾーン
 * （{@link UserZoneLocalDateTimeParser#SERVER_ZONE}）の壁時計として保持されているので、そのゾーンで瞬間へ変換する。</p>
 *
 * <p>CMP-260909-2152: {@code work_date} は勤務日、{@code close_period_key}（YYYY-MM）は明細が属する締め期間。
 * 締めが無い・特定できない明細は null。</p>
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
        Instant recordedAt,

        @JsonProperty("confirmed_at")
        Instant confirmedAt,

        @JsonProperty("work_date")
        LocalDate workDate,

        @JsonProperty("close_period_key")
        String closePeriodKey
) {

    /** Entity と、明細が属する締め期間キー（特定できなければ null）から変換する。 */
    public static ConfirmedConsumptionItem from(ShiftBudgetConsumptionEntity entity, String closePeriodKey) {
        return new ConfirmedConsumptionItem(
                entity.getId(),
                entity.getShiftId(),
                entity.getSlotId(),
                entity.getUserId(),
                entity.getHours(),
                entity.getHourlyRateSnapshot(),
                entity.getAmount(),
                entity.getCurrency(),
                toInstant(entity.getRecordedAt()),
                toInstant(entity.getConfirmedAt()),
                entity.getWorkDate(),
                closePeriodKey);
    }

    private static Instant toInstant(LocalDateTime serverWallClock) {
        return serverWallClock == null ? null
                : serverWallClock.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant();
    }
}
