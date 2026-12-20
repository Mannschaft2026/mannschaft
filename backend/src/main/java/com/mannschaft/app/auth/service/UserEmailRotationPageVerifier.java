package com.mannschaft.app.auth.service;

import com.mannschaft.app.common.EncryptionService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 鍵移行のページ単位検算。全件の昇格可否を単独で決めない。 */
@Component
final class UserEmailRotationPageVerifier {
    record PageSummary(int count, Long lastId, boolean hasMore) { }

    UserEmailRotationPageVerifier(JdbcTemplate jdbc, UserEmailLookup lookup,
            EncryptionService encryption, UserEmailRotationState state) { }

    PageSummary verifyPage(Long afterId, int batchSize) {
        throw new IllegalStateException("メール照合鍵のページ検算は未実装です");
    }
}
