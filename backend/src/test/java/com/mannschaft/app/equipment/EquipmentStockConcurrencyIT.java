package com.mannschaft.app.equipment;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.equipment.dto.AssignEquipmentRequest;
import com.mannschaft.app.equipment.dto.BulkAssignRequest;
import com.mannschaft.app.equipment.dto.ReturnEquipmentRequest;
import com.mannschaft.app.equipment.entity.EquipmentAssignmentEntity;
import com.mannschaft.app.equipment.entity.EquipmentItemEntity;
import com.mannschaft.app.equipment.service.EquipmentAssignmentService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.ScopeLifecycleRaceTestSupport;
import com.mannschaft.app.team.entity.TeamEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** 在庫行を握って並行した取引を両方待たせ、解放後の応答とコミット済みDBを検証する。 */
@DisplayName("CMP-261105-0349 AC-3 備品の在庫書き込みの並行性")
class EquipmentStockConcurrencyIT extends AbstractMySqlIntegrationTest {

    @PersistenceContext private EntityManager entityManager;
    @Autowired private EquipmentAssignmentService assignments;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private long teamId;
    private long itemId;
    private long actorId;

    enum Operations {
        LAST_UNIT,
        REPEAT_RETURN,
        DISTINCT_RETURNS,
        ASSIGN_AND_RETURN
    }

    @ParameterizedTest
    @EnumSource(Operations.class)
    @DisplayName("在庫1個の単件・一括貸出、同一・異なる貸出の返却、貸出と返却が同時でも在庫が一致する")
    void AC_0349_並行する書き込みで未返却数と在庫が一致する(Operations operations) throws Exception {
        List<Long> loans = prepare(switch (operations) {
            case LAST_UNIT -> 0;
            case REPEAT_RETURN, ASSIGN_AND_RETURN -> 1;
            case DISTINCT_RETURNS -> 2;
        }, operations == Operations.LAST_UNIT ? 1 : 2);
        Callable<String> assign = () -> outcome(() -> assignments.assignForTeam(teamId, itemId, actorId,
                new AssignEquipmentRequest(actorId, 1, null, null)));
        List<String> results = switch (operations) {
            case LAST_UNIT -> contend(loans, assign, () -> outcome(() -> assignments.bulkAssignForTeam(
                    teamId, itemId, actorId, new BulkAssignRequest(
                            List.of(new BulkAssignRequest.BulkAssignEntry(actorId, 1)), null, null))));
            case REPEAT_RETURN -> contend(loans, () -> returnLoan(loans.getFirst()), () -> returnLoan(loans.getFirst()));
            case DISTINCT_RETURNS -> contend(loans, () -> returnLoan(loans.getFirst()), () -> returnLoan(loans.getLast()));
            case ASSIGN_AND_RETURN -> contend(loans, assign, () -> returnLoan(loans.getFirst()));
        };
        switch (operations) {
            case LAST_UNIT -> assertThat(results).containsExactlyInAnyOrder("成功", "EQUIPMENT_003");
            case REPEAT_RETURN -> assertThat(results).containsExactlyInAnyOrder("成功", "EQUIPMENT_004");
            case DISTINCT_RETURNS, ASSIGN_AND_RETURN -> assertThat(results).containsExactly("成功", "成功");
        }

        int expected = operations == Operations.LAST_UNIT || operations == Operations.ASSIGN_AND_RETURN ? 1 : 0;
        assertThat(jdbc.queryForObject("SELECT assigned_quantity FROM equipment_items WHERE id = ?",
                Integer.class, itemId)).isEqualTo(expected);
        assertThat(jdbc.queryForObject("""
                SELECT COALESCE(SUM(quantity), 0) FROM equipment_assignments
                WHERE equipment_item_id = ? AND returned_at IS NULL
                """, Integer.class, itemId)).isEqualTo(expected);
    }

    @Test
    @DisplayName("AC-0349-5: 貸出記録を書いた後の在庫更新が失敗すると両方がロールバックされる")
    void AC_0349_在庫更新の途中失敗は貸出記録も戻す() {
        prepare(0, 1);
        String trigger = "equipment_stock_trial_" + itemId;
        String createTrigger = """
                CREATE TRIGGER %s BEFORE UPDATE ON equipment_items FOR EACH ROW
                BEGIN
                    IF NEW.id = %d THEN
                        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP-0349 在庫更新失敗の試練';
                    END IF;
                END
                """.formatted(trigger, itemId);
        jdbc.execute(createTrigger);
        try {
            assertThatThrownBy(() -> assignments.assignForTeam(teamId, itemId, actorId,
                    new AssignEquipmentRequest(actorId, 1, null, null)))
                    .hasStackTraceContaining("CMP-0349 在庫更新失敗の試練");
            assertThat(jdbc.queryForObject("SELECT assigned_quantity FROM equipment_items WHERE id = ?",
                    Integer.class, itemId)).isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM equipment_assignments WHERE equipment_item_id = ?",
                    Integer.class, itemId)).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER " + trigger);
        }
    }

    private List<Long> prepare(int openLoans, int quantity) {
        return new TransactionTemplate(transactionManager).execute(tx -> {
            TeamEntity team = TeamEntity.builder().name("在庫並行試練")
                    .slug("equipment-" + UUID.randomUUID().toString().substring(0, 20))
                    .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(false).build();
            entityManager.persist(team);
            teamId = team.getId();
            UserEntity actor = UserEntity.builder().email("equipment-" + UUID.randomUUID() + "@example.com")
                    .lastName("在庫").firstName("試練").displayName("在庫並行試練")
                    .status(UserEntity.UserStatus.ACTIVE).isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
            entityManager.persist(actor);
            actorId = actor.getId();
            RoleSeedSupport.ensureCanonical(entityManager, "ADMIN");
            MembershipTestHelper.insertMembership(entityManager, actorId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(entityManager, actorId, "ADMIN", teamId, null);
            EquipmentItemEntity item = EquipmentItemEntity.builder().teamId(teamId).name("在庫並行試練")
                    .quantity(quantity).assignedQuantity(openLoans).qrCode("equipment-" + UUID.randomUUID()).build();
            entityManager.persist(item);
            itemId = item.getId();
            return IntStream.range(0, openLoans).mapToObj(index -> {
                EquipmentAssignmentEntity loan = EquipmentAssignmentEntity.builder().equipmentItemId(itemId)
                        .quantity(1).assignedToUserId(actorId).assignedByUserId(actorId)
                        .assignedAt(LocalDateTime.now()).build();
                entityManager.persist(loan);
                return loan.getId();
            }).toList();
        });
    }

    @AfterEach
    void 試練で作成した行を片付ける() {
        jdbc.update("DELETE FROM equipment_assignments WHERE equipment_item_id = ?", itemId);
        jdbc.update("DELETE FROM equipment_items WHERE id = ?", itemId);
        jdbc.update("DELETE FROM user_roles WHERE user_id = ? AND team_id = ?", actorId, teamId);
        jdbc.update("DELETE FROM memberships WHERE user_id = ? AND scope_type = 'TEAM' AND scope_id = ?", actorId, teamId);
        jdbc.update("DELETE FROM users WHERE id = ?", actorId);
        new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                ScopeLifecycleRaceTestSupport.deleteOwnedLockIfPresent(entityManager, "TEAM", teamId));
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
    }

    private List<String> contend(List<Long> loans, Callable<String> first, Callable<String> second) throws Exception {
        try (var pool = Executors.newFixedThreadPool(2)) {
            Future<String> firstResult;
            Future<String> secondResult;
            try (Connection holder = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
                 PreparedStatement lock = holder.prepareStatement("SELECT id FROM equipment_items WHERE id = ? FOR UPDATE")) {
                holder.setAutoCommit(false);
                lock.setLong(1, itemId);
                try (var rows = lock.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                }
                try {
                    firstResult = pool.submit(first);
                    secondResult = pool.submit(second);
                    awaitWriters(loans, firstResult, secondResult);
                } finally {
                    holder.rollback();
                }
            }
            return List.of(firstResult.get(10, TimeUnit.SECONDS), secondResult.get(10, TimeUnit.SECONDS));
        }
    }

    private void awaitWriters(List<Long> loans, Future<?> first, Future<?> second) throws SQLException {
        // 先着は備品行を、後着は親の共通ロック行を待つ。旧経路の貸出記録行待ちも観測する。
        String sql = """
                SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID)
                FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l
                  ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD'
                  AND ((l.INDEX_NAME = 'PRIMARY'
                        AND ((l.OBJECT_NAME = 'equipment_items' AND l.LOCK_DATA = ?)
                          OR (l.OBJECT_NAME = 'equipment_assignments' AND l.LOCK_DATA IN (?, ?))))
                    OR l.OBJECT_NAME = 'scope_lifecycle_locks')
                """;
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement query = root.prepareStatement(sql)) {
            query.setString(1, Long.toString(itemId));
            query.setString(2, loans.isEmpty() ? "" : loans.getFirst().toString());
            query.setString(3, loans.isEmpty() ? "" : loans.getLast().toString());
            await("在庫の並行書き込みがどちらも行ロックを待つ")
                    .atMost(Duration.ofSeconds(15)).pollInterval(Duration.ofMillis(50))
                    .failFast("競合を起こす前に書き込みが完了した", () -> first.isDone() || second.isDone())
                    .until(() -> {
                        LockDataPageResidency.touch(root, "equipment_items", itemId);
                        if (!loans.isEmpty()) {
                            LockDataPageResidency.touch(root, "equipment_assignments", loans.toArray());
                        }
                        try (var rows = query.executeQuery()) {
                            return rows.next() && rows.getInt(1) == 2;
                        }
                    });
        }
    }

    private String returnLoan(long id) {
        return outcome(() -> assignments.returnForTeam(teamId, itemId, actorId, new ReturnEquipmentRequest(id, null)));
    }

    private String outcome(Runnable write) {
        try {
            write.run();
            return "成功";
        } catch (BusinessException e) {
            return e.getErrorCode().getCode();
        }
    }
}
