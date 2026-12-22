package com.mannschaft.app.billing.api.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

/** 運営限定の価格確認待ち表示。Stripe の不透明参照や payload を含めない。 */
@Getter
@Builder
@Schema(name = "BillingPriceReconcileHoldResponse")
public class BillingPriceReconcileHoldResponse {
    private final UUID contractId;
    private final String productKind;
    private final String productKey;
    private final String scopeKind;
    private final Long scopeId;
    private final String reason;
    private final Instant checkedAt;
    @Schema(description = "保存された価格帯の単価。小数を丸めない10進文字列。")
    private final String expectedUnitAmount;
    @Schema(description = "今回の再照合で観測した単価。一覧では保存していないため null。")
    private final String observedUnitAmount;
    @Schema(description = "保存された期待単価の通貨。観測単価の通貨とは別。")
    private final String currency;
    @Schema(description = "今回の観測単価に対応する通貨。観測できない場合は null。")
    private final String observedCurrency;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "再照合後の確認結果。一覧では省略。", allowableValues = {"HELD", "RECOVERED", "UNVERIFIED"})
    private final String status;
}
