package com.mannschaft.app.auth.service;

import com.mannschaft.app.common.EncryptionService;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** 鍵移行中の有限ページのみを検算する。昇格や進捗の永続化は行わない。 */
@Component
final class UserEmailRotationPageVerifier {
    private static final int MAX_BATCH_SIZE = 1000;
    enum PendingRule { REQUIRED, OPTIONAL, EMPTY, ACTIVE_ONLY }

    record PageSummary(int count, Long lastId, boolean hasMore) { }
    private record Row(long id, String ciphertext, String lookup, String next) {
        @Override public String toString() { return "Row[redacted]"; }
    }

    private final JdbcTemplate jdbc;
    private final UserEmailLookup lookup;
    private final EncryptionService encryption;
    private final UserEmailRotationState state;

    UserEmailRotationPageVerifier(JdbcTemplate jdbc, UserEmailLookup lookup,
            EncryptionService encryption, UserEmailRotationState state) {
        this.jdbc = jdbc;
        this.lookup = lookup;
        this.encryption = encryption;
        this.state = state;
    }

    PageSummary verifyPage(Long afterId, int batchSize) {
        if (batchSize < 1 || batchSize > MAX_BATCH_SIZE || (afterId != null && afterId < 0)) {
            throw new IllegalArgumentException("ページ指定が不正です");
        }
        // lockForWriter は実 TX と JPA/JDBC の同一接続を検証し、状態行を共有ロックする。
        UserEmailRotationState.Snapshot before = state.lockForWriter();
        if (!"DUAL".equals(before.state())) {
            throw new IllegalStateException("メール照合状態が検算に適していません");
        }
        return verifyPage(before, afterId, batchSize, PendingRule.REQUIRED);
    }

    /** 呼出し側が同じ TX で状態行と停止証明を保持する。 */
    long verifyAll(UserEmailRotationState.Snapshot snapshot, boolean requireOldEmpty) {
        return verifyAll(snapshot, requireOldEmpty ? PendingRule.EMPTY : PendingRule.REQUIRED);
    }

    long verifyAll(UserEmailRotationState.Snapshot snapshot, PendingRule rule) {
        long verified = 0;
        PageSummary page = new PageSummary(0, null, true);
        while (page.hasMore()) {
            page = verifyPage(snapshot, page.lastId(), MAX_BATCH_SIZE, rule);
            verified = Math.addExact(verified, page.count());
        }
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM users", Long.class);
        if (total == null || total != verified) throw new IllegalStateException("メール照合の全件数が一致しません");
        return verified;
    }

    PageSummary verifyPage(UserEmailRotationState.Snapshot snapshot, Long afterId, int batchSize,
            PendingRule rule) {
        // 生 SQL により論理削除済みも含め、状態行と利用者行の共有ロックを TX 終了まで保持する。
        String select = "SELECT id, email_ciphertext, email_lookup, email_lookup_next FROM users";
        String page = " ORDER BY id LIMIT ? FOR SHARE";
        RowMapper<Row> rowMapper = (rs, index) ->
                new Row(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4));
        List<Row> rows = afterId == null
                ? jdbc.query(select + page, rowMapper, batchSize + 1)
                : jdbc.query(select + " WHERE id > ?" + page, rowMapper, afterId, batchSize + 1);
        int count = Math.min(rows.size(), batchSize);
        for (int i = 0; i < count; i++) {
            Row row = rows.get(i);
            verifyRow(snapshot, row.ciphertext(), new UserEmailLookup.SlotValues(row.lookup(), row.next()), rule);
        }
        Long lastId = count == 0 ? afterId : Long.valueOf(rows.get(count - 1).id());
        return new PageSummary(count, lastId, rows.size() > batchSize);
    }

    void verifyRow(UserEmailRotationState.Snapshot snapshot, String ciphertext,
            UserEmailLookup.SlotValues actual, PendingRule rule) {
        var active = snapshot.slot();
        String current = actual.at(active);
        String pending = actual.at(active.other());
        if (ciphertext == null || current == null || (rule == PendingRule.REQUIRED && pending == null)) {
            throw new IllegalStateException("メール照合値が欠落しています");
        }
        if (rule == PendingRule.EMPTY && pending != null) {
            throw new IllegalStateException("廃止対象のメール照合値が残っています");
        }
        String email = encryption.decrypt(ciphertext);
        boolean checkPending = rule != PendingRule.ACTIVE_ONLY && pending != null;
        var expected = lookup.writeValues(email, active, checkPending);
        if (email == null || !Objects.equals(expected.at(active), current)
                || (checkPending && !Objects.equals(expected.at(active.other()), pending))) {
            throw new IllegalStateException("メール照合値が一致しません");
        }
    }
}
