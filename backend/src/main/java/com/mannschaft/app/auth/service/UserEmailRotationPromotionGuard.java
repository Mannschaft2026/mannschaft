package com.mannschaft.app.auth.service;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** 昇格の前提検査。昇格操作は実装しない。 */
@Component
final class UserEmailRotationPromotionGuard {
    private final UserEmailRotationDdlCheckpoint checkpoints;

    UserEmailRotationPromotionGuard(UserEmailRotationDdlCheckpoint checkpoints) {
        this.checkpoints = checkpoints;
    }

    /** 将来の昇格側はこの検査と変更を同じ TX に保つ必要がある。 */
    void requireReady(UUID operationId) {
        checkpoints.requirePromotionEvidence(operationId);
    }
}
