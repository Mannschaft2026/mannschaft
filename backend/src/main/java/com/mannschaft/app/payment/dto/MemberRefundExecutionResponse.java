package com.mannschaft.app.payment.dto;

import java.util.UUID;

/** 返金の受付状態。最終確定は Stripe Webhook の反映を待つ。 */
public record MemberRefundExecutionResponse(UUID attemptId, String status) { }
