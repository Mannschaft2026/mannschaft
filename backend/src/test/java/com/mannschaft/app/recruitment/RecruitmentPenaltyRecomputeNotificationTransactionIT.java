package com.mannschaft.app.recruitment;

import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentPenaltySettingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import com.mannschaft.app.recruitment.service.RecruitmentPenaltyRecomputeBatch;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** DISPUTE_REVOKED の確定後だけ実MySQLへ本人通知を記録するトランザクション境界テスト。 */
class RecruitmentPenaltyRecomputeNotificationTransactionIT extends AbstractMySqlIntegrationTest {

    private static final String SOURCE_TYPE = "RECRUITMENT_PENALTY";

    @Autowired
    private RecruitmentPenaltyRecomputeBatch batch;

    @Autowired
    private RecruitmentUserPenaltyRepository penaltyRepository;

    @Autowired
    private RecruitmentPenaltySettingRepository settingRepository;

    @Autowired
    private NotificationRepository notificationRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private TransactionTemplate readCommitted() {
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return transaction;
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long userId;
    private Long penaltyId;
    private Long settingId;
    private Long teamId;

    @AfterEach
    void cleanup() {
        if (penaltyId != null) {
            jdbcTemplate.update("DELETE FROM notifications WHERE source_type = ? AND source_id = ?", SOURCE_TYPE, penaltyId);
            penaltyRepository.deleteById(penaltyId);
        }
        if (settingId != null) {
            settingRepository.deleteById(settingId);
        }
        if (teamId != null) {
            jdbcTemplate.update("DELETE FROM teams WHERE id = ?", teamId);
        }
        if (userId != null) {
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    @Test
    void committedRecomputeLiftsOnceWithDisputeRevokedAndNotifiesOnlyOnceAcrossReruns() {
        userId = createUser();
        penaltyId = createActivePenaltyWithDisabledSetting(userId);

        RecruitmentPenaltyRecomputeBatch target = AopTestUtils.getUltimateTargetObject(batch);
        readCommitted().executeWithoutResult(status -> target.recomputePenalties());

        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(notificationRepository.countBySourceTypeAndSourceId(SOURCE_TYPE, penaltyId)).isEqualTo(1));
        RecruitmentUserPenaltyEntity penalty = penaltyRepository.findById(penaltyId).orElseThrow();
        assertThat(penalty.getLiftReason()).isEqualTo(PenaltyLiftReason.DISPUTE_REVOKED);
        assertThat(penalty.getLiftedAt()).isNotNull();

        readCommitted().executeWithoutResult(status -> target.recomputePenalties());
        assertThat(notificationRepository.countBySourceTypeAndSourceId(SOURCE_TYPE, penaltyId)).isEqualTo(1);
    }

    @Test
    void rolledBackRecomputeDoesNotCreateNotification() {
        userId = createUser();
        penaltyId = createActivePenaltyWithDisabledSetting(userId);

        RecruitmentPenaltyRecomputeBatch target = AopTestUtils.getUltimateTargetObject(batch);
        readCommitted().executeWithoutResult(status -> {
            target.recomputePenalties();
            status.setRollbackOnly();
        });

        assertThat(notificationRepository.countBySourceTypeAndSourceId(SOURCE_TYPE, penaltyId)).isZero();
        assertThat(penaltyRepository.findById(penaltyId).orElseThrow().getLiftedAt()).isNull();
    }

    private Long createActivePenaltyWithDisabledSetting(Long targetUserId) {
        LocalDateTime now = LocalDateTime.now();
        teamId = createTeam();
        RecruitmentPenaltySettingEntity setting = RecruitmentPenaltySettingEntity.builder()
                .scopeType(RecruitmentScopeType.TEAM).scopeId(teamId).build();
        setting.update(false, 3, 180, 30, PenaltyApplyScope.THIS_SCOPE_ONLY, false, 30);
        settingId = settingRepository.save(setting).getId();
        return penaltyRepository.save(RecruitmentUserPenaltyEntity.builder()
                .userId(targetUserId)
                .scopeType(RecruitmentScopeType.TEAM)
                .scopeId(teamId)
                .triggeredBySettingId(settingId)
                .triggeredNoShowCount(3)
                .startedAt(now.minusDays(1))
                .expiresAt(now.plusDays(30))
                .build()).getId();
    }

    private Long createUser() {
        String email = "cmp019-wave15-" + System.nanoTime() + "@example.test";
        jdbcTemplate.update("""
                INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status,
                    is_searchable, handle_searchable, contact_approval_required, online_visibility,
                    dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted,
                    follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at)
                VALUES (?, ?, 'CMP019', 'Wave15', 'CMP019 Wave15', 'ACTIVE',
                    1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())
                """, com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(jdbcTemplate, email).ciphertext(), com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(jdbcTemplate, email).lookup());
        return jdbcTemplate.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, com.mannschaft.app.support.test.MembershipTestHelper.userEmailColumns(jdbcTemplate, email).lookup());
    }

    private Long createTeam() {
        String name = "CMP019 Wave15 " + System.nanoTime();
        String slug = "cmp019-wave15-" + Long.toUnsignedString(System.nanoTime(), 36);
        jdbcTemplate.update("""
                INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, updated_at)
                VALUES (?, 'PUBLIC', 1, 0, 0, ?, NOW(), NOW())
                """, name, slug);
        return jdbcTemplate.queryForObject("SELECT id FROM teams WHERE slug = ?", Long.class, slug);
    }
}
