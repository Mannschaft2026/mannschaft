package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetClosePeriodResolver;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Set;

/**
 * 割当と重なる締め期間一覧の応答（CMP-260909-2152）。組織の一覧（{@link ClosePeriodListResponse}）の項目に、
 * この割当が締め済みかを示す {@code closed} を足した形。
 *
 * <p>{@code ended}（期間が終了した）と {@code closed}（この割当×期間キーに CLOSED の締めイベントがある。
 * PREPARED・ABORTED は含まない）は別のもの。</p>
 */
public record AllocationClosePeriodListResponse(@JsonProperty("items") List<AllocationClosePeriodItem> items) {

    /** 割当の締め期間の1件。 */
    public record AllocationClosePeriodItem(
            @JsonProperty("period_key") String periodKey,
            @JsonProperty("period_start") LocalDate periodStart,
            @JsonProperty("period_end") LocalDate periodEnd,
            @JsonProperty("closing_day") int closingDay,
            @JsonProperty("ended") boolean ended,
            @JsonProperty("closed") boolean closed
    ) {
    }

    /**
     * @param closedKeys   この割当で締め済みの期間キー
     * @param businessDate サーバーの業務日。期間終了日がこの日以前なら終了済み
     */
    public static AllocationClosePeriodListResponse from(List<ShiftBudgetClosePeriodResolver.ResolvedPeriod> periods,
                                                         Set<YearMonth> closedKeys, LocalDate businessDate) {
        return new AllocationClosePeriodListResponse(periods.stream()
                .map(p -> new AllocationClosePeriodItem(p.periodKey().toString(), p.start(), p.end(), p.closingDay(),
                        !p.end().isAfter(businessDate), closedKeys.contains(p.periodKey())))
                .toList());
    }
}
