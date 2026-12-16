package com.mannschaft.app.social.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.social.SocialErrorCode;
import com.mannschaft.app.social.dto.FollowOperationResponse;
import com.mannschaft.app.social.entity.TeamFriendFollowOperationEntity;
import com.mannschaft.app.social.entity.TeamFriendPairStateEntity;
import com.mannschaft.app.social.repository.TeamFriendFollowOperationRepository;
import com.mannschaft.app.social.repository.TeamFriendPairStateRepository;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

/** フレンド書込を取消、確定、再送に共通するペア行で調停する。 */
@Service
class TeamFriendOperations {

    private static final int MYSQL_NOWAIT = 3572;
    private static final int MYSQL_LOCK_WAIT_TIMEOUT = 1205;
    private static final int OPERATION_TTL_MINUTES = 15;

    private final TeamFriendPairStateRepository pairs;
    private final TeamFriendFollowOperationRepository operations;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate write;

    TeamFriendOperations(TeamFriendPairStateRepository pairs, TeamFriendFollowOperationRepository operations,
                         JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.pairs = pairs;
        this.operations = operations;
        this.jdbc = jdbc;
        this.write = new TransactionTemplate(transactionManager);
        write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    Optional<TeamFriendPairStateEntity> findPair(long source, long target) {
        return pairs.findByTeamAIdAndTeamBId(Math.min(source, target), Math.max(source, target));
    }

    TeamFriendPairStateEntity ensurePair(long source, long target) {
        return findPair(source, target).orElseGet(() -> {
            try {
                return write.execute(status -> {
                    createPair(Math.min(source, target), Math.max(source, target));
                    return findPair(source, target).orElseThrow();
                });
            } catch (DataAccessException exception) {
                if (isMySqlError(exception, MYSQL_LOCK_WAIT_TIMEOUT)) {
                    throw new BusinessException(SocialErrorCode.FRIEND_NOWAIT_TIMEOUT, exception);
                }
                throw exception;
            }
        });
    }

    private void createPair(long first, long second) {
        // ペア初回作成だけ一意制約上で競合し得る。接続プールへ返す前に設定を元に戻す。
        jdbc.execute((ConnectionCallback<Void>) connection -> {
            try (var session = connection.createStatement()) {
                int oldTimeout;
                try (var result = session.executeQuery("SELECT @@SESSION.innodb_lock_wait_timeout")) {
                    result.next();
                    oldTimeout = result.getInt(1);
                }
                session.execute("SET SESSION innodb_lock_wait_timeout = 1");
                try (var insert = connection.prepareStatement("""
                        INSERT INTO team_friend_pair_states (id, team_a_id, team_b_id, a_to_b_generation,
                            b_to_a_generation, created_at, updated_at)
                        VALUES (UUID_TO_BIN(?), ?, ?, 0, 0, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))
                        ON DUPLICATE KEY UPDATE id = id
                        """)) {
                    insert.setString(1, UuidV7.generate().toString());
                    insert.setLong(2, first);
                    insert.setLong(3, second);
                    insert.executeUpdate();
                } finally {
                    session.execute("SET SESSION innodb_lock_wait_timeout = " + oldTimeout);
                }
            }
            return null;
        });
    }

    FollowOperationResponse prepare(long source, long target, long actor) {
        ensurePair(source, target);
        return write.execute(status -> {
            var pair = findPair(source, target).orElseThrow();
            var now = utcNow();
            var expiresAt = now.plus(OPERATION_TTL_MINUTES, ChronoUnit.MINUTES);
            var operation = operations.save(new TeamFriendFollowOperationEntity(
                    pair, actor, source < target, now, expiresAt));
            return new FollowOperationResponse(operation.getId(), expiresAt, target);
        });
    }

    void requireValid(TeamFriendPairStateEntity pair, UUID operationId, long actor, boolean aToB) {
        requireMatching(operations.findUnexpired(operationId.toString()), pair, actor, aToB);
    }

    TeamFriendFollowOperationEntity lockOperation(TeamFriendPairStateEntity pair, UUID operationId,
                                                  long actor, boolean aToB) {
        return requireMatching(operations.lockUnexpired(operationId.toString()), pair, actor, aToB);
    }

    private TeamFriendFollowOperationEntity requireMatching(Optional<TeamFriendFollowOperationEntity> operation,
                                                             TeamFriendPairStateEntity pair, long actor, boolean aToB) {
        return operation.filter(row -> row.getActorUserId() == actor
                        && row.getPairStateId().equals(pair.getId())
                        && row.isAToB() == aToB
                        && row.getCancelGeneration() == pair.generation(aToB))
                .orElseThrow(() -> new BusinessException(SocialErrorCode.FRIEND_FOLLOW_OPERATION_INVALID));
    }

    void discard(TeamFriendFollowOperationEntity operation) {
        operations.delete(operation);
    }

    <T> T withPair(TeamFriendPairStateEntity pair, Function<TeamFriendPairStateEntity, T> body) {
        return write.execute(status -> {
            TeamFriendPairStateEntity locked;
            try {
                locked = pairs.lockPair(pair.getId().toString()).orElseThrow();
            } catch (DataAccessException exception) {
                if (isMySqlError(exception, MYSQL_NOWAIT)) {
                    throw new PairBusyException(exception);
                }
                throw exception;
            }
            return body.apply(locked);
        });
    }

    Instant utcNow() {
        // DB の UTC 壁時計を Instant に変換する。Entity の LocalDateTime は JST 壁時計として保存される。
        LocalDateTime value = jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", LocalDateTime.class);
        return value.toInstant(ZoneOffset.UTC);
    }

    static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_COMMITTED) {
                    action.run();
                }
            }
        });
    }

    private static boolean isMySqlError(Throwable failure, int expectedCode) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && sql.getErrorCode() == expectedCode) {
                return true;
            }
        }
        return false;
    }

    static class PairBusyException extends RuntimeException {
        PairBusyException(Throwable cause) {
            super(cause);
        }
    }
}
