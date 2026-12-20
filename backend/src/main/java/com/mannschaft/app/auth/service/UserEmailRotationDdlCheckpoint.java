package com.mannschaft.app.auth.service;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** DDL 前後の記録境界。DDL 自体は実行しない。 */
@Component
final class UserEmailRotationDdlCheckpoint {
    void recordIntent(UUID operationId) {
        throw new IllegalStateException("DDL 意図の記録は未実装です");
    }
    void recordApplied(UUID operationId) {
        throw new IllegalStateException("DDL 適用の記録は未実装です");
    }
}
