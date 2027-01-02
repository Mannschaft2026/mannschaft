package com.mannschaft.app.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.payment.service.MembershipApprovalAttemptStore;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class MembershipApprovalAttemptStoreIT extends AbstractMySqlIntegrationTest {
    @Autowired MembershipApprovalAttemptStore store;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired javax.sql.DataSource dataSource;

    @BeforeEach void applyMigration() {
        jdbc.execute("DROP TABLE IF EXISTS membership_approval_attempts");
        new ResourceDatabasePopulator(new ClassPathResource(
                "db/migration/V307.20261219150042__create_membership_approval_attempts.sql")).execute(dataSource);
    }

    @Test void 未確定の同一対象は別承認でも二重予約できず遷移は一度だけ() {
        UUID id = UUID.randomUUID();
        UUID approvalId = UUID.randomUUID();
        long item = Math.abs(id.getMostSignificantBits());
        var attempt = new MembershipApprovalAttemptStore.Attempt(id, approvalId, "SUBSCRIBE", item,
                1001L, 2002L, "a".repeat(64), "snapshot", "PREPARED", null, null);
        store.prepare(attempt);
        assertThat(store.advance(id, "PREPARED", "RESERVED", null, null)).isTrue();
        var reserved = store.findByApproval(approvalId).orElseThrow();
        assertThat(reserved).usingRecursiveComparison().ignoringFields("stage").isEqualTo(attempt);
        assertThat(reserved.stage()).isEqualTo("RESERVED");
        var duplicate = new MembershipApprovalAttemptStore.Attempt(UUID.randomUUID(), UUID.randomUUID(),
                "SUBSCRIBE", item, 1001L, 2002L, "a".repeat(64), "snapshot", "PREPARED", null, null);
        store.prepare(duplicate);
        assertThatThrownBy(() -> store.advance(duplicate.id(), "PREPARED", "RESERVED", null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(store.advance(id, "RESERVED", "CONSUMING", null, null)).isTrue();
        assertThat(store.advance(id, "RESERVED", "CONSUMING", null, null)).isFalse();
    }
    @Test void 期限切れの未消費見積だけを消し不確定試行は残す() {
        UUID approval = UUID.randomUUID();
        UUID id = UUID.randomUUID();
        var prepared = new MembershipApprovalAttemptStore.Attempt(id, approval, "SUBSCRIBE", 99998L,
                99999L, 2002L, "b".repeat(64), "snapshot", "PREPARED", null, null);
        store.prepare(prepared);
        UUID activeId = UUID.randomUUID();
        var active = new MembershipApprovalAttemptStore.Attempt(activeId, UUID.randomUUID(), "SUBSCRIBE", 99997L,
                99999L, 2002L, "d".repeat(64), "snapshot", "PREPARED", null, null);
        store.prepare(active);
        assertThat(store.advance(activeId, "PREPARED", "RESERVED", null, null)).isTrue();
        jdbc.update("UPDATE membership_approval_attempts SET created_at = UTC_TIMESTAMP(6) - INTERVAL 6 MINUTE WHERE id IN (UUID_TO_BIN(?), UUID_TO_BIN(?))", id.toString(), activeId.toString());
        assertThat(store.findByApproval(approval)).isEmpty();
        var next = new MembershipApprovalAttemptStore.Attempt(UUID.randomUUID(), UUID.randomUUID(), "SUBSCRIBE", 99998L,
                99999L, 2002L, "c".repeat(64), "snapshot", "PREPARED", null, null);
        store.prepare(next);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM membership_approval_attempts WHERE id = UUID_TO_BIN(?)", Integer.class, id.toString())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM membership_approval_attempts WHERE id = UUID_TO_BIN(?)", Integer.class, activeId.toString())).isOne();
    }

    @Test void 二つの加入見積から実行できるのは一件だけ() {
        long itemId = 900000000000000000L + Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 1000000000L);
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        store.prepare(new MembershipApprovalAttemptStore.Attempt(firstId, UUID.randomUUID(), "SUBSCRIBE", itemId,
                1001L, 2002L, "a".repeat(64), "first", "PREPARED", null, null));
        store.prepare(new MembershipApprovalAttemptStore.Attempt(secondId, UUID.randomUUID(), "SUBSCRIBE", itemId,
                1001L, 2002L, "a".repeat(64), "second", "PREPARED", null, null));
        assertThat(store.advance(firstId, "PREPARED", "RESERVED", null, null)).isTrue();
        assertThatThrownBy(() -> store.advance(secondId, "PREPARED", "RESERVED", null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test void DB接続が非UTCでも作成時刻と有効期間はUTCで揃う() throws Exception {
        try (var connection = dataSource.getConnection()) {
            var scopedJdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
            String originalZone = scopedJdbc.queryForObject("SELECT @@session.time_zone", String.class);
            try {
                scopedJdbc.update("SET SESSION time_zone = ?", "+09:00");
                var scopedStore = new MembershipApprovalAttemptStore(scopedJdbc);
                UUID id = UUID.randomUUID();
                UUID approvalId = UUID.randomUUID();
                var prepared = new MembershipApprovalAttemptStore.Attempt(id, approvalId, "SUBSCRIBE",
                        99995L, 99996L, 2002L, "b".repeat(64), "snapshot", "PREPARED", null, null);
                scopedStore.prepare(prepared);
                assertThat(scopedStore.findByApproval(approvalId)).contains(prepared);
                assertThat(scopedJdbc.queryForObject("SELECT ABS(TIMESTAMPDIFF(SECOND, created_at, UTC_TIMESTAMP(6))) "
                        + "FROM membership_approval_attempts WHERE id = UUID_TO_BIN(?)", Long.class, id.toString()))
                        .isLessThanOrEqualTo(5L);

                scopedJdbc.update("SET SESSION time_zone = ?", "-08:00");
                assertThat(scopedStore.advance(id, "PREPARED", "RESERVED", null, null)).isTrue();
                assertThat(scopedJdbc.queryForObject("SELECT ABS(TIMESTAMPDIFF(SECOND, updated_at, UTC_TIMESTAMP(6))) "
                        + "FROM membership_approval_attempts WHERE id = UUID_TO_BIN(?)", Long.class, id.toString()))
                        .isLessThanOrEqualTo(5L);
                assertThat(scopedStore.withinRetryWindow(id)).isTrue();

                scopedJdbc.update("UPDATE membership_approval_attempts SET created_at = UTC_TIMESTAMP(6) - INTERVAL 13 HOUR "
                        + "WHERE id = UUID_TO_BIN(?)", id.toString());
                assertThat(scopedStore.withinRetryWindow(id)).isFalse();
            } finally {
                scopedJdbc.update("SET SESSION time_zone = ?", originalZone);
            }
        }
    }

    @Test void 古い加入試行は自動再送せず排他も維持する() {
        UUID id = UUID.randomUUID();
        var attempt = new MembershipApprovalAttemptStore.Attempt(id, UUID.randomUUID(), "SUBSCRIBE", 88881L,
                88882L, 2002L, "a".repeat(64), "snapshot", "PREPARED", null, null);
        store.prepare(attempt);
        assertThat(store.advance(id, "PREPARED", "RESERVED", null, null)).isTrue();
        assertThat(store.withinRetryWindow(id)).isTrue();
        jdbc.update("UPDATE membership_approval_attempts SET created_at = UTC_TIMESTAMP(6) - INTERVAL 13 HOUR WHERE id = UUID_TO_BIN(?)", id.toString());
        assertThat(store.withinRetryWindow(id)).isFalse();
        var replacement = new MembershipApprovalAttemptStore.Attempt(UUID.randomUUID(), UUID.randomUUID(), "SUBSCRIBE", 88881L,
                88882L, 2002L, "b".repeat(64), "snapshot", "PREPARED", null, null);
        store.prepare(replacement);
        assertThatThrownBy(() -> store.advance(replacement.id(), "PREPARED", "RESERVED", null, null))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

}
