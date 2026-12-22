package com.mannschaft.app.auth.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

/** 保護者同意失効によるアカウント匿名化。メール等の個人情報を含めない。 */
@Getter
public class ParentalConsentAccountAnonymizedEvent extends BaseEvent {
    private final Long userId;

    public ParentalConsentAccountAnonymizedEvent(Long userId) {
        this.userId = userId;
    }
}
