package com.mannschaft.app.payment.escrow.dto;

import com.mannschaft.app.payment.escrow.EscrowStatus;

import java.util.UUID;

/** エスクローの状態と金額。決済情報は承認済み専用 API だけで取得する。 */
public record RecruitmentPaymentResponse(
        String clientSecret,
        UUID escrowTransactionId,
        EscrowStatus status,
        long faceAmount,
        long chargeAmount,
        long applicationFeeAmount,
        String currency,
        boolean confirmationRequired) {
}
