package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Builder;

import java.math.BigDecimal;
import java.util.List;

/**
 * CMP-260910-1558: 割当の確定済み消化の一覧と解除可否。
 *
 * <ul>
 *   <li>{@code confirmed_count} / {@code confirmed_amount}: 生存 CONFIRMED 消化の件数と合計
 *       （割当削除の可否判定・確定額表示と同じ定義）</li>
 *   <li>{@code posted_amount}: 会計へ計上済みの金額（生存する月次集計仕訳の合計。無ければ 0）</li>
 *   <li>{@code releasable}: 確定済み消化があり、かつ会計へ何も計上されていない（{@code posted_amount = 0}）とき true</li>
 * </ul>
 */
@Builder
public record ConfirmedConsumptionListResponse(

        @JsonProperty("allocation_id")
        Long allocationId,

        @JsonProperty("confirmed_count")
        long confirmedCount,

        @JsonProperty("confirmed_amount")
        BigDecimal confirmedAmount,

        @JsonProperty("posted_amount")
        BigDecimal postedAmount,

        @JsonProperty("releasable")
        boolean releasable,

        @JsonProperty("items")
        List<ConfirmedConsumptionItem> items
) {
}
