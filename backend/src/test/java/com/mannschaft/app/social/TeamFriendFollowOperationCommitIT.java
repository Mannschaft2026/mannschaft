package com.mannschaft.app.social;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** 業務トランザクションの終了後に、実MySQLへ配送された通知と監査を確認する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TeamFriendFollowOperationCommitIT extends FriendRequestDatabaseFixture {

    @Autowired private JdbcTemplate jdbc;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;
    private Long reverseActor;

    @Test
    void フレンド保存失敗は原子的に戻り再送で成立と監査通知が一度だけ確定する() throws Exception {
        reverseActor = transactions.execute(status -> {
            Long actorId = actor("ADMIN", target.getId(), false);
            followRow(FollowerType.TEAM, target.getId(), FollowerType.TEAM, own.getId());
            return actorId;
        });
        String forward = issueFollowOperation(admin, own, target).path("operationId").asText();
        String trigger = "cmp1328_friend_failure_" + own.getId();
        jdbc.execute("""
                CREATE TRIGGER %s BEFORE INSERT ON team_friends FOR EACH ROW
                BEGIN
                    IF NEW.team_a_id = %d AND NEW.team_b_id = %d THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-261021-1328 rollback fixture';
                    END IF;
                END
                """.formatted(trigger, Math.min(own.getId(), target.getId()), Math.max(own.getId(), target.getId())));
        try {
            assertThat(followRequest(admin, own, target, forward).getResponse().getStatus()).isEqualTo(500);
            assertThat(follows.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.TEAM, own.getId(), FollowerType.TEAM, target.getId())).isFalse();
            assertThat(friends.findByTeamAIdAndTeamBId(Math.min(own.getId(), target.getId()),
                    Math.max(own.getId(), target.getId()))).isEmpty();
            awaitEventPool();
            assertThat(auditCount()).isZero();
            assertThat(noticeCount(admin) + noticeCount(reverseActor)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER " + trigger);
        }
        JsonNode completed = submit(forward);
        assertThat(completed.path("mutual").asBoolean()).isTrue();
        assertThat(submit(forward)).isEqualTo(completed);
        awaitEventPool();
        assertThat(auditCount()).isEqualTo(2);
        assertThat(noticeCount(admin)).isEqualTo(1);
        assertThat(noticeCount(reverseActor)).isEqualTo(1);
    }

    @AfterEach
    void コミットした試験データを所有IDで片付ける() throws Exception {
        if (admin == null) return;
        awaitEventPool();
        transactions.executeWithoutResult(status -> {
            cleanupCommittedRelations(jdbc);
            jdbc.update("""
                    DELETE FROM notifications WHERE actor_id = ? AND user_id IN (?, ?)
                       AND notification_type = 'FRIEND_ESTABLISHED'
                    """, admin, admin, reverseActor);
            jdbc.update("""
                    DELETE FROM audit_logs WHERE user_id = ? AND event_type IN ('TEAM_FOLLOW', 'FRIEND_ESTABLISHED')
                    """, admin);
            jdbc.update("DELETE FROM user_roles WHERE user_id IN (?, ?)", admin, reverseActor);
            jdbc.update("DELETE FROM memberships WHERE user_id IN (?, ?)", admin, reverseActor);
            jdbc.update("DELETE FROM users WHERE id IN (?, ?)", admin, reverseActor);
            jdbc.update("DELETE FROM teams WHERE id IN (?, ?)", own.getId(), target.getId());
        });
    }

    private JsonNode submit(String operationId) throws Exception {
        var result = followRequest(admin, own, target, operationId);
        JsonNode response = json(result);
        assertThat(result.getResponse().getStatus()).as("応答コード: %s", response.path("error").path("code"))
                .isEqualTo(201);
        return response.path("data");
    }

    private void awaitEventPool() throws Exception {
        eventPool.submit(() -> { }).get(30, TimeUnit.SECONDS);
        await().atMost(Duration.ofSeconds(30)).until(() -> eventPool.getActiveCount() == 0
                && eventPool.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private long auditCount() {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM audit_logs WHERE user_id = ? AND event_type IN ('TEAM_FOLLOW', 'FRIEND_ESTABLISHED')
                """, Long.class, admin);
    }

    private long noticeCount(Long actor) {
        return jdbc.queryForObject("""
                SELECT COUNT(*) FROM notifications WHERE actor_id = ? AND user_id = ?
                   AND notification_type = 'FRIEND_ESTABLISHED'
                """, Long.class, admin, actor);
    }
}
