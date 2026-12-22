package com.mannschaft.app.billing.api.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

/** 請求担当の引継ぎを承認した結果。専用カード方式では Checkout へ遷移しない。 */
@Getter
@Builder
@Schema(name = "BillingPayerHandoverAcceptResponse", description = "請求担当引継の承諾結果")
public class PayerHandoverAcceptResponse {

    @Schema(description = "引継要求 ID")
    private final String handoverRequestId;

    @Schema(description = "承諾後の状態。REQUIRES_PAYMENT_METHOD は支払い方法未登録による差し戻し")
    private final String status;

    @Schema(description = "引継先として先行作成された契約 ID（PENDING_HANDOVER 状態。差し戻し時は null）")
    private final String newContractId;

    @Schema(description = "新 payer が決済を完了するための Checkout URL（差し戻し時は null）")
    private final String checkoutUrl;

    @Schema(description = "初回請求の状態（承認後、入金確認を別に通知する）")
    private final String paymentPhase;
}
