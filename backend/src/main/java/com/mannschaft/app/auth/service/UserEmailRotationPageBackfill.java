package com.mannschaft.app.auth.service;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** 状態ロック・ページ更新・進捗保存を同じTXで行うための未接続境界。 */
@Component
final class UserEmailRotationPageBackfill {
    record PageSummary(int count, Long lastId, boolean hasMore) { }

    PageSummary backfillPage(UUID operationId, int batchSize) {
        throw new IllegalStateException("メール照合値のページ補完は未実装です");
    }
}
