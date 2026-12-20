package com.mannschaft.app.auth.service;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** 全件検算の境界。停止証明と検算が整うまでは呼出しを拒否する。 */
@Component
final class UserEmailRotationFullVerifier {
    void verify(UUID operationId, int pageSize, long expectedCount) {
        throw new IllegalStateException("メール照合の全件検算は未実装です");
    }
}
