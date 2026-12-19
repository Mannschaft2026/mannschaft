package com.mannschaft.app.billing.api.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/** 解約撤回は本人が確認した内容と同じ試行だけで実行する。 */
public record BillingResumeRequest(@NotNull @PositiveOrZero Long version, UUID transactionId,
                                   @Size(max = 30000) String approvalContext) { }
