package com.mannschaft.app.billing.api.dto;

import com.mannschaft.app.billing.BillingPlanChangeCancellationStatus;
import java.util.UUID;

/** 取消受付と、再取得時にも表示する直近の決着。 */
public record BillingPlanChangeCancellationResponse(
        UUID changeId, UUID operationId, BillingPlanChangeCancellationStatus status) {
}
