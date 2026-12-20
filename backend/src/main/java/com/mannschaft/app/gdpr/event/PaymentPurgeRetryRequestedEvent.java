package com.mannschaft.app.gdpr.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

/** 会費返金の照合を伴う退会処理の再試行受付。 */
@Getter
public class PaymentPurgeRetryRequestedEvent extends BaseEvent {
    private final Long userId;

    public PaymentPurgeRetryRequestedEvent(Long userId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("削除対象の指定が不正です");
        }
        this.userId = userId;
    }
}
