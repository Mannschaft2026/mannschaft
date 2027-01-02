package com.mannschaft.app.payment.dto;

import java.util.UUID;

/** 取引の本人確認で発行された承認ID。 */
public record MemberRefundExecutionRequest(UUID transactionId) { }
