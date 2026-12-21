package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 合成専用DBで暗黙 commit の前後の進捗と復旧を検査する。 */
@EnabledIf("com.mannschaft.app.auth.service.UserEmailRotationMySqlTestSupport#dockerAvailable")
@ResourceLock(UserEmailRotationMySqlTestSupport.SCHEMA_LOCK)
class UserEmailRotationDdlCheckpointMySqlIT extends UserEmailRotationMySqlTestSupport {
    @Autowired private UserEmailKeySet keys;
    @Autowired private UserEmailLookup lookup;
    @Autowired private com.mannschaft.app.common.EncryptionService encryption;
    @Autowired private UserEmailRotationDdlCheckpoint checkpoints;
    @Autowired private UserEmailRotationPromotionGuard promotionGuard;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    private UUID operation;
    private long epoch;
    private List<Seed> seeds;
    private boolean prepared;

    @BeforeEach void initialize() {
        org.mockito.Mockito.doReturn(true).when(dualAuthorization).allowed();
        org.mockito.Mockito.doNothing().when(quiescence).requireStopped();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            epoch = jdbc.queryForObject("SELECT migration_epoch FROM user_email_key_metadata WHERE singleton_key=1",
                    Long.class);
            seeds = jdbc.query("SELECT id, email_ciphertext, email_lookup_next FROM users", (rs, row) ->
                    new Seed(rs.getLong(1), rs.getString(2), rs.getString(3)));
            int updated = jdbc.update("UPDATE user_email_key_metadata SET migration_state='DUAL', pending_key_id=?, pending_key_check=? "
                    + "WHERE singleton_key=1 AND migration_state='SINGLE' AND active_slot='A' "
                    + "AND pending_key_id IS NULL AND pending_key_check IS NULL",
                    keys.nextId(), keys.next("users.email.lookup-key-check:v1"));
            assertThat(updated).as("共有スキーマの A 単独状態").isEqualTo(1);
            jdbc.update("UPDATE users SET email_lookup_next = NULL");
            for (Seed seed : seeds) {
                String email = encryption.decrypt(seed.ciphertext());
                jdbc.update("UPDATE users SET email_lookup_next = ? WHERE id = ?",
                        lookup.dualValues(email, UserEmailLookup.Slot.A).b(), seed.id());
            }
            operation = UUID.randomUUID();
            jdbc.update("INSERT INTO user_email_rotation_operations (id,active_key,source_epoch,source_slot,target_slot,phase,"
                            + "verified_epoch,verified_count,created_at,updated_at) "
                            + "VALUES (UUID_TO_BIN(?),1,?,'A','B','VERIFIED',?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))",
                    operation.toString(), epoch, epoch, seeds.size());
        });
        prepared = true;
    }

    @AfterEach void cleanup() {
        if (!prepared) return;
        // 暗黙 commit を伴う実 DDL を戻してから、共有スキーマのデータと状態を同じ TX で戻す。
        jdbc.execute("ALTER TABLE users MODIFY COLUMN email_lookup_next VARCHAR(64) NULL");
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            if (operation != null) {
                jdbc.update("DELETE FROM user_email_rotation_operations WHERE id=UUID_TO_BIN(?)", operation.toString());
            }
            jdbc.update("UPDATE users SET email_lookup_next = NULL");
            for (Seed seed : seeds) {
                if (seed.priorLookup() != null) {
                    jdbc.update("UPDATE users SET email_lookup_next = ? WHERE id = ?", seed.priorLookup(), seed.id());
                }
            }
            jdbc.update("UPDATE user_email_key_metadata SET migration_state='SINGLE', pending_key_id=NULL, "
                    + "pending_key_check=NULL WHERE singleton_key=1");
        });
    }
    private void intent() { new TransactionTemplate(transactionManager).executeWithoutResult(s -> checkpoints.recordIntent(operation)); }
    private void applied() { new TransactionTemplate(transactionManager).executeWithoutResult(s -> checkpoints.recordApplied(operation)); }
    private String phase() { return jdbc.queryForObject("SELECT phase FROM user_email_rotation_operations WHERE id=UUID_TO_BIN(?)", String.class, operation.toString()); }
    private void ddl() { jdbc.execute("ALTER TABLE users MODIFY COLUMN email_lookup_next VARCHAR(64) NOT NULL"); }

    @Test void recordsIntentAndRecoversAfterDdlBeforeAppliedRecord() {
        intent();
        assertThat(phase()).isEqualTo("DDL_INTENT");
        ddl(); // 実 DDL は暗黙 commit。直後のプロセス喪失を、次の別 TX で再開する。
        assertThat(phase()).isEqualTo("DDL_INTENT");
        applied();
        assertThat(phase()).isEqualTo("DDL_APPLIED");
    }
    @Test void rejectsAppliedRecordIfActualDdlHasNotRun() {
        intent();
        assertThatThrownBy(this::applied).isInstanceOf(IllegalStateException.class).hasMessageContaining("NOT NULL");
        assertThat(phase()).isEqualTo("DDL_INTENT");
    }
    @Test void rejectsUnexpectedDdlWithoutCommittedIntent() {
        ddl();
        assertThatThrownBy(this::applied).isInstanceOf(IllegalStateException.class).hasMessageContaining("進捗");
        assertThat(phase()).isEqualTo("VERIFIED");
    }
    @Test void rejectsIntentRecordedAfterUnexpectedDdl() {
        ddl();
        assertThatThrownBy(this::intent).isInstanceOf(IllegalStateException.class).hasMessageContaining("DDL 前");
        assertThat(phase()).isEqualTo("VERIFIED");
    }
    @Test void rejectsChangedEpochWithoutRecordingIntent() {
        jdbc.update("UPDATE user_email_rotation_operations SET verified_epoch=verified_epoch+1 WHERE id=UUID_TO_BIN(?)", operation.toString());
        assertThatThrownBy(this::intent).isInstanceOf(IllegalStateException.class).hasMessageContaining("進捗");
        assertThat(phase()).isEqualTo("VERIFIED");
    }
    @Test void rejectsChangedCountWithoutRecordingIntent() {
        jdbc.update("UPDATE user_email_rotation_operations SET verified_count=verified_count+1 WHERE id=UUID_TO_BIN(?)", operation.toString());
        assertThatThrownBy(this::intent).isInstanceOf(IllegalStateException.class).hasMessageContaining("件数");
        assertThat(phase()).isEqualTo("VERIFIED");
    }
    @Test void rejectsUnprovenStopWithoutRecordingIntent() {
        org.mockito.Mockito.doCallRealMethod().when(quiescence).requireStopped();
        assertThatThrownBy(this::intent).isInstanceOf(IllegalStateException.class).hasMessageContaining("停止を証明できません");
        assertThat(phase()).isEqualTo("VERIFIED");
    }
    @Test void promotionCheckAcceptsOnlyCompletedEvidenceAndLeavesMetadataUnchanged() {
        prepareApplied();
        checkPromotion();
        assertPromotionState();
    }
    @Test void promotionCheckRejectsMissingAppliedPhase() {
        intent();
        ddl();
        assertThatThrownBy(this::checkPromotion).isInstanceOf(IllegalStateException.class).hasMessageContaining("進捗");
        assertThat(phase()).isEqualTo("DDL_INTENT");
        assertMetadataUnchanged();
    }
    @Test void promotionCheckRejectsChangedEpoch() {
        prepareApplied();
        jdbc.update("UPDATE user_email_rotation_operations SET verified_epoch=verified_epoch+1 WHERE id=UUID_TO_BIN(?)", operation.toString());
        assertThatThrownBy(this::checkPromotion).isInstanceOf(IllegalStateException.class).hasMessageContaining("進捗");
        assertPromotionState();
    }
    @Test void promotionCheckRejectsChangedCount() {
        prepareApplied();
        jdbc.update("UPDATE user_email_rotation_operations SET verified_count=verified_count+1 WHERE id=UUID_TO_BIN(?)", operation.toString());
        assertThatThrownBy(this::checkPromotion).isInstanceOf(IllegalStateException.class).hasMessageContaining("件数");
        assertPromotionState();
    }
    @Test void promotionCheckRejectsChangedActualSchema() {
        prepareApplied();
        jdbc.execute("ALTER TABLE users MODIFY COLUMN email_lookup_next VARCHAR(64) NULL");
        assertThatThrownBy(this::checkPromotion).isInstanceOf(IllegalStateException.class).hasMessageContaining("NOT NULL");
        assertPromotionState();
    }
    @Test void promotionCheckRejectsMissingSourceConstraint() {
        prepareApplied();
        jdbc.execute("ALTER TABLE users MODIFY COLUMN email_lookup VARCHAR(64) NULL");
        try {
            assertThatThrownBy(this::checkPromotion).isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("NOT NULL");
            assertPromotionState();
        } finally {
            jdbc.execute("ALTER TABLE users MODIFY COLUMN email_lookup VARCHAR(64) NOT NULL");
        }
    }

    @Test void promotionCheckRejectsUnprovenStop() {
        prepareApplied();
        org.mockito.Mockito.doCallRealMethod().when(quiescence).requireStopped();
        assertThatThrownBy(this::checkPromotion).isInstanceOf(IllegalStateException.class).hasMessageContaining("停止を証明できません");
        assertPromotionState();
    }
    private void prepareApplied() { intent(); ddl(); applied(); }
    private void checkPromotion() { new TransactionTemplate(transactionManager).executeWithoutResult(s -> promotionGuard.requireReady(operation)); }
    private void assertPromotionState() { assertThat(phase()).isEqualTo("DDL_APPLIED"); assertMetadataUnchanged(); }
    private void assertMetadataUnchanged() {
        assertThat(jdbc.queryForObject("SELECT migration_state='DUAL' AND active_slot='A' AND migration_epoch=? "
                + "FROM user_email_key_metadata WHERE singleton_key=1", Boolean.class, epoch)).isTrue();
    }
    private record Seed(long id, String ciphertext, String priorLookup) {
        @Override public String toString() { return "Seed[redacted]"; }
    }
}
