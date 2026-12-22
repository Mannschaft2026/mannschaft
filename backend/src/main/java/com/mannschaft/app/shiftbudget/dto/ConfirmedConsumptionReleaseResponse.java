package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;

/**
 * CMP-260910-1558: 確定済み消化の解除結果。
 */
public record ConfirmedConsumptionReleaseResponse(

        @JsonProperty("allocation_id")
        Long allocationId,

        @JsonProperty("released_count")
        int releasedCount,

        @JsonProperty("released_amount")
        BigDecimal releasedAmount
) {
}
