package com.mannschaft.app.social;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.social.repository.TeamFriendFollowOperationRepository;
import com.mannschaft.app.team.entity.TeamEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.http.MediaType;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** 実JWT・MySQLを通してフォロー操作の発行、確定、取消を確認する。 */
class TeamFriendFollowOperationContractIT extends FriendRequestContractFixture {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private TeamFriendFollowOperationRepository operations;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventPool;

    @Test
    void 同じ操作の再送は元のIDを返し取消後は元の操作もキーなしも復活できない() throws Exception {
        String operationId = prepare();
        JsonNode created = submit(operationId, 201);
        assertThat(submit(operationId, 201)).isEqualTo(created);
        assertThat(submit(prepare(), 409).path("code").asText()).isEqualTo("SOCIAL_102");

        unfollow(admin, own, target);
        assertThat(submit(operationId, 409).path("code").asText()).isEqualTo("SOCIAL_114");
        var oldClient = sendFollow(admin, own, target, false);
        assertThat(oldClient.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(oldClient).path("error").path("code").asText()).isEqualTo("SOCIAL_114");
        assertThat(pending(admin, own, 0, 20).path("data").isEmpty()).isTrue();

        assertThat(submit(prepare(), 201).path("followId").asLong())
                .isNotEqualTo(created.path("followId").asLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 保存前の明示取消は当該操作だけを失効させる(boolean otherAlreadyApplied) throws Exception {
        String waiting = prepare();
        String other = prepare();
        Long existing = otherAlreadyApplied ? submit(other, 201).path("followId").asLong() : null;
        assertStatus(auth(delete(BASE + "/follow/{target}", own.getSlug(), target.getId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("operationId", waiting))), admin), 204);
        assertThat(submit(waiting, 409).path("code").asText()).isEqualTo("SOCIAL_114");
        long applied = submit(other, 201).path("followId").asLong();
        assertThat(applied).isPositive();
        if (otherAlreadyApplied) {
            assertThat(applied).isEqualTo(existing);
        }
    }

    @Test
    void 同じチームの別管理者も発行元の操作を確定できない() throws Exception {
        String operation = prepare();
        Long anotherAdmin = actor("ADMIN", own.getId(), false);
        var request = post(BASE + "/follow", own.getSlug()).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("targetTeamId", target.getId(), "operationId", operation)));
        var result = mvc.perform(auth(request, anotherAdmin)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(json(result).path("error").path("code").asText()).isEqualTo("SOCIAL_114");
        assertThat(submit(operation, 201).path("followId").asLong()).isPositive();
    }

    @Test
    void 双方向だけ保存済みの状態は既存フォローIDを保って修復する() throws Exception {
        var forward = followRow(FollowerType.TEAM, own.getId(), FollowerType.TEAM, target.getId());
        followRow(FollowerType.TEAM, target.getId(), FollowerType.TEAM, own.getId());
        String operation = prepare();
        JsonNode repaired = submit(operation, 201);
        assertThat(repaired.path("followId").asLong()).isEqualTo(forward.getId());
        assertThat(repaired.path("teamFriendId").asLong()).isPositive();
        assertThat(repaired.path("mutual").asBoolean()).isTrue();
        assertThat(submit(operation, 201)).isEqualTo(repaired);

        assertStatus(auth(delete(BASE + "/follow/{target}", own.getSlug(), target.getId())
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("operationId", operation))), admin), 204);
        assertThat(submit(operation, 409).path("code").asText()).isEqualTo("SOCIAL_114");
        assertThat(follows.findByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                FollowerType.TEAM, own.getId(), FollowerType.TEAM, target.getId()))
                .map(row -> row.getId()).contains(forward.getId());
        assertThat(friends.findByTeamAIdAndTeamBId(Math.min(own.getId(), target.getId()),
                Math.max(own.getId(), target.getId())))
                .map(row -> row.getId()).contains(repaired.path("teamFriendId").asLong());
    }

    @Test
    void 未発行の操作IDではフォローできない() throws Exception {
        assertThat(submit(UUID.randomUUID().toString(), 409).path("code").asText())
                .isEqualTo("SOCIAL_114");
        assertThat(pending(admin, own, 0, 20).path("data").isEmpty()).isTrue();
    }

    @Test
    void 期限切れのIDは掃除前も後も拒否し有効な操作を残す() throws Exception {
        String old = prepare();
        String current = prepare();
        em.flush();
        jdbc.update("""
                UPDATE team_friend_follow_operations
                   SET created_at = UTC_TIMESTAMP(6) - INTERVAL 26 HOUR,
                       expires_at = UTC_TIMESTAMP(6) - INTERVAL 25 HOUR
                 WHERE id = UUID_TO_BIN(?)
                """, old);
        assertThat(submit(old, 409).path("code").asText()).isEqualTo("SOCIAL_114");

        operations.purgeExpiredBatch();

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM team_friend_follow_operations WHERE id = UUID_TO_BIN(?)",
                Integer.class, old)).isZero();
        assertThat(submit(old, 409).path("code").asText()).isEqualTo("SOCIAL_114");
        assertThat(submit(current, 201).path("followId").asLong()).isPositive();
    }

    @Test
    void 同じペアにだけ待機を返し別ペアはロック中も書き込める() throws Exception {
        var another = team();
        String waiting = prepare();
        String unrelated = prepare(another);
        TestTransaction.flagForCommit();
        TestTransaction.end();

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (var worker = Executors.newSingleThreadExecutor()) {
            var holder = worker.submit(() -> transactions.executeWithoutResult(status -> {
                jdbc.queryForObject("""
                        SELECT 1 FROM team_friend_pair_states
                         WHERE team_a_id = ? AND team_b_id = ? FOR UPDATE
                        """, Integer.class, Math.min(own.getId(), target.getId()), Math.max(own.getId(), target.getId()));
                locked.countDown();
                awaitLatch(release);
            }));
            try {
                awaitLatch(locked);
                JsonNode pending = submit(waiting, 202);
                assertThat(pending.path("followId").isNull()).isTrue();
                assertThat(pending.path("createdAt").isNull()).isTrue();
                assertThat(pending.path("retryAfterSeconds").asInt()).isEqualTo(5);
                assertThat(submit(UUID.randomUUID().toString(), 409).path("code").asText()).isEqualTo("SOCIAL_114");
                assertThat(sendFollow(admin, own, target, false).getResponse().getStatus()).isEqualTo(409);
                assertThat(follows.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                        FollowerType.TEAM, own.getId(), FollowerType.TEAM, target.getId())).isFalse();
                assertThat(submit(unrelated, another, 201).path("followId").asLong()).isPositive();
            } finally {
                release.countDown();
                holder.get(10, TimeUnit.SECONDS);
            }
            assertThat(submit(waiting, 201).path("followId").asLong()).isPositive();
        } finally {
            jdbc.update("""
                    DELETE FROM team_friend_follow_operations WHERE actor_user_id = ?
                    """, admin);
            jdbc.update("DELETE FROM follows WHERE follower_type = 'TEAM' AND follower_id = ?", own.getId());
            jdbc.update("DELETE FROM team_friend_pair_states WHERE team_a_id = ? OR team_b_id = ?",
                    own.getId(), own.getId());
        }
    }

    @Test
    void 同じ操作と逆方向を並行確定し保存済み取消と交差した旧操作を拒否する() throws Exception {
        Long reverseActor = actor("ADMIN", target.getId(), false);
        String forward = prepare();
        String reverse = prepare(reverseActor, target, own);
        TestTransaction.flagForCommit();
        TestTransaction.end();

        try (var workers = Executors.newFixedThreadPool(3)) {
            CountDownLatch ready = new CountDownLatch(3);
            CountDownLatch start = new CountDownLatch(1);
            var first = workers.submit(() -> attemptTogether(ready, start, admin, own, target, forward));
            var replay = workers.submit(() -> attemptTogether(ready, start, admin, own, target, forward));
            var other = workers.submit(() -> attemptTogether(ready, start, reverseActor, target, own, reverse));
            awaitLatch(ready);
            start.countDown();

            for (var request : List.of(first, replay, other)) {
                assertThat(request.get(30, TimeUnit.SECONDS).getResponse().getStatus()).isIn(201, 202);
            }
            var reverseResult = followRequest(reverseActor, target, own, reverse);
            assertThat(reverseResult.getResponse().getStatus()).isEqualTo(201);
            JsonNode established = submit(forward, 201);
            assertThat(established.path("mutual").asBoolean()).isTrue();
            var reverseReplay = followRequest(reverseActor, target, own, reverse);
            assertThat(reverseReplay.getResponse().getStatus()).isEqualTo(201);
            assertThat(json(reverseReplay).path("data").path("teamFriendId").asLong())
                    .isEqualTo(established.path("teamFriendId").asLong());
            assertThat(submit(forward, 201).path("followId").asLong())
                    .isEqualTo(established.path("followId").asLong());

            CountDownLatch crossingReady = new CountDownLatch(2);
            CountDownLatch crossingStart = new CountDownLatch(1);
            var resent = workers.submit(() -> attemptTogether(crossingReady, crossingStart, admin, own, target, forward));
            var cancelled = workers.submit(() -> {
                crossingReady.countDown();
                awaitLatch(crossingStart);
                return mvc.perform(auth(delete(BASE + "/follow/{target}", own.getSlug(), target.getId()), admin))
                        .andReturn();
            });
            awaitLatch(crossingReady);
            crossingStart.countDown();
            assertThat(resent.get(30, TimeUnit.SECONDS).getResponse().getStatus()).isIn(201, 202, 409);
            int cancelStatus = cancelled.get(30, TimeUnit.SECONDS).getResponse().getStatus();
            assertThat(cancelStatus).isIn(204, 409);
            if (cancelStatus == 409) {
                unfollow(admin, own, target);
            }
            assertThat(submit(forward, 409).path("code").asText()).isEqualTo("SOCIAL_114");
            assertThat(follows.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.TEAM, own.getId(), FollowerType.TEAM, target.getId())).isFalse();
            assertThat(follows.existsByFollowerTypeAndFollowerIdAndFollowedTypeAndFollowedId(
                    FollowerType.TEAM, target.getId(), FollowerType.TEAM, own.getId())).isTrue();
        } finally {
            cleanupCommittedRelations();
        }
    }

    @Test
    void フレンド保存失敗は原子的に戻り再送で成立と監査通知が一度だけ確定する() throws Exception {
        Long reverseActor = actor("ADMIN", target.getId(), false);
        followRow(FollowerType.TEAM, target.getId(), FollowerType.TEAM, own.getId());
        String forward = prepare();
        TestTransaction.flagForCommit();
        TestTransaction.end();

        String trigger = "cmp1328_friend_failure_" + own.getId();
        try {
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
            JsonNode completed = submit(forward, 201);
            assertThat(completed.path("mutual").asBoolean()).isTrue();
            assertThat(submit(forward, 201)).isEqualTo(completed);
            awaitEventPool();
            assertThat(auditCount()).isEqualTo(2);
            assertThat(noticeCount(admin)).isEqualTo(1);
            assertThat(noticeCount(reverseActor)).isEqualTo(1);
        } finally {
            cleanupCommittedRelations();
        }
    }

    private MvcResult attemptTogether(CountDownLatch ready, CountDownLatch start, Long actor,
                                     TeamEntity source, TeamEntity destination, String operation) throws Exception {
        ready.countDown();
        awaitLatch(start);
        return followRequest(actor, source, destination, operation);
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

    private void cleanupCommittedRelations() {
        jdbc.update("""
                DELETE op FROM team_friend_follow_operations op
                JOIN team_friend_pair_states pair_state ON pair_state.id = op.pair_state_id
                WHERE pair_state.team_a_id = ? OR pair_state.team_b_id = ?
                """, own.getId(), own.getId());
        jdbc.update("DELETE FROM team_friends WHERE team_a_id = ? OR team_b_id = ?", own.getId(), own.getId());
        jdbc.update("""
                DELETE FROM follows WHERE follower_type = 'TEAM' AND followed_type = 'TEAM'
                   AND (follower_id = ? OR followed_id = ?)
                """, own.getId(), own.getId());
        jdbc.update("DELETE FROM team_friend_pair_states WHERE team_a_id = ? OR team_b_id = ?",
                own.getId(), own.getId());
    }

    private static void awaitLatch(CountDownLatch latch) {
        try {
            assertThat(latch.await(30, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("並行試練の待ち合わせが中断された", exception);
        }
    }

    private String prepare() throws Exception {
        return prepare(target);
    }

    private String prepare(TeamEntity destination) throws Exception {
        return prepare(admin, own, destination);
    }

    private String prepare(Long actor, TeamEntity source, TeamEntity destination) throws Exception {
        var result = mvc.perform(auth(post(BASE + "/follow-operations", source.getSlug())
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("targetTeamSlug", destination.getSlug()))), actor))
                .andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(201);
        JsonNode data = json(result).path("data");
        assertThat(data.path("targetTeamId").asLong()).isEqualTo(destination.getId());
        String operationId = data.path("operationId").asText();
        assertThat(UUID.fromString(operationId).version()).isEqualTo(7);
        em.flush();
        Long ttlSeconds = jdbc.queryForObject("""
                SELECT HEX(op.id) AS operation_hex, op.actor_user_id, op.a_to_b, op.cancel_generation,
                       pair_state.team_a_id, pair_state.team_b_id,
                       CASE WHEN op.a_to_b THEN pair_state.a_to_b_generation ELSE pair_state.b_to_a_generation END
                           AS current_generation,
                       TIMESTAMPDIFF(SECOND, op.created_at, op.expires_at) AS issued_ttl_seconds,
                       TIMESTAMPDIFF(SECOND, UTC_TIMESTAMP(6), op.expires_at) AS ttl_seconds
                  FROM team_friend_follow_operations op
                  JOIN team_friend_pair_states pair_state ON pair_state.id = op.pair_state_id
                 WHERE op.id = UUID_TO_BIN(?)
                """, (row, ignored) -> {
            assertThat(row.getString("operation_hex")).isEqualToIgnoringCase(operationId.replace("-", ""));
            assertThat(row.getLong("actor_user_id")).isEqualTo(actor);
            assertThat(row.getBoolean("a_to_b")).isEqualTo(source.getId() < destination.getId());
            assertThat(row.getLong("team_a_id")).isEqualTo(Math.min(source.getId(), destination.getId()));
            assertThat(row.getLong("team_b_id")).isEqualTo(Math.max(source.getId(), destination.getId()));
            assertThat(row.getLong("cancel_generation")).isEqualTo(row.getLong("current_generation"));
            assertThat(row.getLong("issued_ttl_seconds")).isEqualTo(900L);
            return row.getLong("ttl_seconds");
        }, operationId);
        assertThat(ttlSeconds).as("DB UTCで有効期限より前").isBetween(1L, 900L);
        return operationId;
    }

    private JsonNode submit(String operationId, int status) throws Exception {
        return submit(operationId, target, status);
    }

    private JsonNode submit(String operationId, TeamEntity destination, int status) throws Exception {
        var result = followRequest(admin, own, destination, operationId);
        JsonNode response = json(result);
        assertThat(result.getResponse().getStatus()).as("応答コード: %s", response.path("error").path("code"))
                .isEqualTo(status);
        return response.path(status < 300 ? "data" : "error");
    }

    private MvcResult followRequest(Long actor, TeamEntity source, TeamEntity destination, String operationId)
            throws Exception {
        return mvc.perform(auth(post(BASE + "/follow", source.getSlug())
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("targetTeamId", destination.getId(),
                        "operationId", operationId))), actor)).andReturn();
    }
}
