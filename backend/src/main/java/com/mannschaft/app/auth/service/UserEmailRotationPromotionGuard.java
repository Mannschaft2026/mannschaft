package com.mannschaft.app.auth.service;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** 昇格の前提検査。昇格操作は実装しない。 */
@Component
final class UserEmailRotationPromotionGuard {
    void requireReady(UUID operationId) {
        throw new IllegalStateException("メール照合の昇格検査は未実装です");
    }
}
