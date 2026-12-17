package com.mannschaft.app.member;

import com.mannschaft.app.auth.dto.RequestWithdrawalRequest;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserService;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeService;
import com.mannschaft.app.gdpr.service.GdprPurgeRetryFacade;
import com.mannschaft.app.gdpr.entity.AccountPurgeCompletionStatusEntity;
import java.time.LocalDateTime;
import com.mannschaft.app.member.entity.MemberProfileEntity;
import com.mannschaft.app.member.entity.TeamPageEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 完全削除イベント後もチームの歴代紹介を保持する契約。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TeamMemberProfilePurgeRetentionIT extends AbstractMySqlIntegrationTest {
    private static final long OWNER = 918050801L;
    private static final long OTHER = 918050802L;
    @Autowired private TransactionTemplate tx;
    @Autowired private EntityManager em;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher publisher;
    @Autowired private GdprPurgeRetryFacade retry;
    @Autowired private UserService users;
    @Autowired private AccountPurgeService purge;
    @Autowired @Qualifier("purge-pool") private ThreadPoolTaskExecutor purgePool;

    @Test
    void 完全削除後はチーム紹介だけ本人との紐付けを解除し内容と公開範囲を維持する() {
        List<Long> pageIds = new ArrayList<>();
        List<Long> profileIds = new ArrayList<>();
        try {
            tx.executeWithoutResult(s -> {
                for (int i = 0; i < 3; i++) {
                    TeamPageEntity page = TeamPageEntity.builder()
                            .teamId(i == 2 ? null : 918050810L + i)
                            .organizationId(i == 2 ? 918050820L : null)
                            .title("歴代").slug("retention-" + i)
                            .pageType(i == 1 ? PageType.YEARLY : PageType.MAIN)
                            .year(i == 1 ? (short) 2024 : null)
                            .status(PageStatus.PUBLISHED).visibility(PageVisibility.MEMBERS_ONLY).build();
                    em.persist(page); em.flush(); pageIds.add(page.getId());
                    MemberProfileEntity profile = MemberProfileEntity.builder().teamPageId(page.getId())
                            .userId(OWNER).displayName("歴代の名前").photoS3Key("test/team-shared-photo")
                            .bio("紹介本文").position("役職").customFieldValues("{\"1\":\"値\"}")
                            .isVisible(i != 1).build();
                    em.persist(profile); em.flush(); profileIds.add(profile.getId());
                }
                MemberProfileEntity other = MemberProfileEntity.builder().teamPageId(pageIds.get(0))
                        .userId(OTHER).displayName("他人").photoS3Key("test/team-shared-photo").build();
                em.persist(other); em.flush(); profileIds.add(other.getId());
                AccountPurgeCompletionStatusEntity status = new AccountPurgeCompletionStatusEntity();
                status.setUserId(OWNER); status.setDomainName("member"); status.setStatus("PENDING");
                status.setEmailHash("a".repeat(64)); status.setAttemptedAt(LocalDateTime.now());
                em.persist(status);
            });
            for (int attempt = 0; attempt < 2; attempt++) {
                tx.executeWithoutResult(s -> publisher.publishEvent(new AccountPurgedEvent(OWNER, "a".repeat(64))));
                await().atMost(Duration.ofSeconds(20)).until(() -> purgePool.getActiveCount() == 0 && purgePool.getThreadPoolExecutor().getQueue().isEmpty());
            }
            assertThat(jdbc.queryForObject("SELECT status FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'member'", String.class, OWNER)).isEqualTo("SUCCESS");
            for (int i = 0; i < 2; i++) {
                var row = jdbc.queryForMap("SELECT user_id, display_name, photo_s3_key, bio, position, custom_field_values, is_visible FROM member_profiles WHERE id = ?", profileIds.get(i));
                assertThat(row.get("user_id")).isNull();
                assertThat(row.get("display_name")).isEqualTo("歴代の名前");
                assertThat(row.get("photo_s3_key")).isEqualTo("test/team-shared-photo");
                assertThat(row.get("bio")).isEqualTo("紹介本文");
                assertThat(row.get("position")).isEqualTo("役職");
                assertThat(row.get("custom_field_values").toString()).contains("値");
                assertThat(jdbc.queryForObject("SELECT is_visible FROM member_profiles WHERE id = ?", Boolean.class, profileIds.get(i))).isEqualTo(i == 0);
            }
            assertThat(jdbc.queryForObject("SELECT user_id FROM member_profiles WHERE id = ?", Long.class, profileIds.get(2))).isEqualTo(OWNER);
            assertThat(jdbc.queryForObject("SELECT user_id FROM member_profiles WHERE id = ?", Long.class, profileIds.get(3))).isEqualTo(OTHER);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM team_pages WHERE id IN (?, ?, ?) AND visibility = 'MEMBERS_ONLY'", Long.class, pageIds.toArray())).isEqualTo(3);
        } finally {
            jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'member'", OWNER);
            for (Long id : profileIds) jdbc.update("DELETE FROM member_profiles WHERE id = ?", id);
            for (Long id : pageIds) jdbc.update("DELETE FROM team_pages WHERE id = ?", id);
        }
    }
    @Test
    void 失敗した完全削除をmemberドメインで再試行できる() {
        List<Long> ids = new ArrayList<>();
        try {
            tx.executeWithoutResult(s -> {
                TeamPageEntity page = TeamPageEntity.builder().teamId(918050899L).title("再試行")
                        .slug("retention-retry").pageType(PageType.MAIN).build();
                em.persist(page); em.flush(); ids.add(page.getId());
                MemberProfileEntity profile = MemberProfileEntity.builder().teamPageId(page.getId())
                        .userId(OWNER).displayName("本人").bio("保持").build();
                em.persist(profile); em.flush(); ids.add(profile.getId());
                AccountPurgeCompletionStatusEntity status = new AccountPurgeCompletionStatusEntity();
                status.setUserId(OWNER); status.setDomainName("member"); status.setStatus("PENDING");
                status.setEmailHash("a".repeat(64)); status.setAttemptedAt(LocalDateTime.now());
                em.persist(status);
            });
            var result = retry.retryDomainPurge(OWNER, "member");
            assertThat(result.succeeded()).isTrue();
            assertThat(result.newStatus()).isEqualTo("SUCCESS");
            assertThat(jdbc.queryForMap("SELECT user_id, bio FROM member_profiles WHERE id = ?", ids.get(1)))
                    .containsEntry("user_id", null).containsEntry("bio", "保持");
        } finally {
            jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'member'", OWNER);
            if (ids.size() > 1) jdbc.update("DELETE FROM member_profiles WHERE id = ?", ids.get(1));
            if (!ids.isEmpty()) jdbc.update("DELETE FROM team_pages WHERE id = ?", ids.get(0));
        }
    }

    @Test
    void 退会の猶予中は紹介を保ち期限後のバッチで紐付けのみ解除する() {
        @SuppressWarnings("unchecked")
        org.springframework.data.redis.core.ValueOperations<String, String> ops =
                org.mockito.Mockito.mock(org.springframework.data.redis.core.ValueOperations.class);
        org.mockito.Mockito.when(redisTemplate.opsForValue()).thenReturn(ops);
        List<Long> ids = new ArrayList<>();
        try {
            tx.executeWithoutResult(s -> {
                UserEntity user = UserEntity.builder().email("retention-" + java.util.UUID.randomUUID() + "@example.test")
                        .lastName("試験").firstName("本人").displayName("本人")
                        .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo").isSearchable(true).build();
                em.persist(user); em.flush(); ids.add(user.getId());
                TeamPageEntity page = TeamPageEntity.builder().teamId(918050898L).title("年度紹介")
                        .slug("retention-real-purge").pageType(PageType.YEARLY).year((short) 2024)
                        .status(PageStatus.PUBLISHED).visibility(PageVisibility.MEMBERS_ONLY).build();
                em.persist(page); em.flush(); ids.add(page.getId());
                MemberProfileEntity profile = MemberProfileEntity.builder().teamPageId(page.getId())
                        .userId(user.getId()).displayName("歴代の名前").photoS3Key("test/team-photo")
                        .bio("紹介本文").position("役職").isVisible(false).build();
                em.persist(profile); em.flush(); ids.add(profile.getId());
            });
            Long userId = ids.get(0);
            users.requestWithdrawal(userId, new RequestWithdrawalRequest(null));
            purge.purgeExpiredAccounts();
            assertThat(jdbc.queryForObject("SELECT user_id FROM member_profiles WHERE id = ?", Long.class, ids.get(2))).isEqualTo(userId);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'member'", Long.class, userId)).isZero();

            // 30日経過を実際のバッチの時刻条件で再現する。
            jdbc.update("UPDATE users SET deleted_at = DATE_SUB(NOW(), INTERVAL 31 DAY) WHERE id = ?", userId);
            purge.purgeExpiredAccounts();
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM account_purge_completion_status WHERE user_id = ? AND domain_name = 'member' AND status = 'SUCCESS'", Long.class, userId)).isEqualTo(1L);
                assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE id = ?", Long.class, userId)).isZero();
                assertThat(jdbc.queryForMap("SELECT user_id, display_name, photo_s3_key, bio, position FROM member_profiles WHERE id = ?", ids.get(2)))
                        .containsEntry("user_id", null).containsEntry("display_name", "歴代の名前")
                        .containsEntry("photo_s3_key", "test/team-photo").containsEntry("bio", "紹介本文").containsEntry("position", "役職");
            });
            assertThat(jdbc.queryForObject("SELECT is_visible FROM member_profiles WHERE id = ?", Boolean.class, ids.get(2))).isFalse();
            assertThat(jdbc.queryForObject("SELECT visibility FROM team_pages WHERE id = ?", String.class, ids.get(1))).isEqualTo("MEMBERS_ONLY");
        } finally {
            await().atMost(Duration.ofSeconds(30)).until(() -> purgePool.getActiveCount() == 0 && purgePool.getThreadPoolExecutor().getQueue().isEmpty());
            if (ids.size() > 2) jdbc.update("DELETE FROM member_profiles WHERE id = ?", ids.get(2));
            if (ids.size() > 1) jdbc.update("DELETE FROM team_pages WHERE id = ?", ids.get(1));
            if (!ids.isEmpty()) {
                jdbc.update("DELETE FROM account_purge_completion_status WHERE user_id = ?", ids.get(0));
                jdbc.update("DELETE FROM users WHERE id = ?", ids.get(0));
            }
        }
    }

}
