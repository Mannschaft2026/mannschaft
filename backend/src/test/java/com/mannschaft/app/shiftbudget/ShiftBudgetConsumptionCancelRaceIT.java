package com.mannschaft.app.shiftbudget;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.event.ShiftArchivedEvent;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetConsumptionReconcileBatchService;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetCancellationAuditService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.awaitility.core.ConditionTimeoutException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * CMP-261021-0717: 整合バッチとAFTER_COMMIT取消リスナーの競合を実MySQLで固定する。
 *
 * <p>外側のTransactionalは付けない。fixtureを明示commitし、第三の接続で割当を保持する。
 * 異なる2つの取消TXが対象割当/消化PKを待つことをperformance_schemaで観測してから解放する。
 * 開始時刻やsleepに依存せず、両経路が取消前のPLANNEDを読んだ競合を再現する。</p>
 * <p>別シフト分30000円を残すので、二重減算後の8400円も非負となる。
 * CHECK違反によるrollbackで二重減算が隠れる検体にはしない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("0717 消化取消の並行冪等性・原子性（実DB）")
class ShiftBudgetConsumptionCancelRaceIT extends AbstractMySqlIntegrationTest {
    @Autowired private ShiftBudgetProperties shiftBudgetProperties;
    private static final BigDecimal FIRST = new BigDecimal("9600");
    private static final BigDecimal SECOND = new BigDecimal("12000");
    private static final BigDecimal OTHER_SHIFT = new BigDecimal("30000");
    private static final BigDecimal TOTAL = FIRST.add(SECOND).add(OTHER_SHIFT);
    private static final Duration LIMIT = Duration.ofSeconds(30);

    @Autowired private TransactionTemplate transactionTemplate;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private DataSource dataSource;
    @Autowired private DomainEventPublisher eventPublisher;
    @Autowired private ShiftBudgetConsumptionReconcileBatchService batch;
    @Autowired private ShiftBudgetConsumptionService consumptionService;
    @Autowired private ShiftBudgetCancellationAuditService cancellationAuditService;
    @Autowired private ShiftScheduleRepository schedules;
    @Autowired private ShiftSlotRepository slots;
    @Autowired private ShiftBudgetAllocationRepository allocations;
    @Autowired private ShiftBudgetConsumptionRepository consumptions;
    @Autowired @Qualifier("event-pool") private ThreadPoolTaskExecutor eventExecutor;
    @PersistenceContext private EntityManager em;

    private Long orgId;
    private Long teamId;
    private Fixture fixture;

    private record Fixture(Long shiftId, Long allocationId, List<Long> targetIds, Long otherId) { }

    @BeforeEach
    void setUp() {
        assertThat(shiftBudgetProperties.isEnabled())
                .as("シフト予算機能は test プロファイルで有効")
                .isTrue();
        String nonce = UUID.randomUUID().toString().replace("-", "").substring(0, 20);
        fixture = transactionTemplate.execute(tx -> {
            orgId = TeamOrgFixtureHelper.insertOrganization(em, "0717組織", "o-" + nonce);
            teamId = TeamOrgFixtureHelper.insertTeam(em, "0717チーム", "t-" + nonce);
            Long shiftId = schedules.save(ShiftBudgetConsumptionCancelRaceTestFixture
                    .schedule(teamId, ShiftScheduleStatus.ARCHIVED)).getId();
            Long otherShift = schedules.save(ShiftBudgetConsumptionCancelRaceTestFixture
                    .schedule(teamId, ShiftScheduleStatus.PUBLISHED)).getId();
            Long allocationId = allocations.save(ShiftBudgetConsumptionCancelRaceTestFixture
                    .allocation(orgId, teamId, TOTAL)).getId();
            Long first = saveConsumption(allocationId, shiftId, FIRST, ShiftBudgetConsumptionStatus.PLANNED);
            Long second = saveConsumption(allocationId, shiftId, SECOND, ShiftBudgetConsumptionStatus.PLANNED);
            Long other = saveConsumption(allocationId, otherShift, OTHER_SHIFT, ShiftBudgetConsumptionStatus.PLANNED);
            return new Fixture(shiftId, allocationId, List.of(first, second), other);
        });
    }

    @AfterEach
    void cleanup() {
        awaitEventsFinished();
        // テスト自身が採番した組織・チームの行だけを撤去する。
        jdbc.update("DELETE FROM audit_logs WHERE organization_id = ?", orgId);
        jdbc.update("DELETE FROM shift_budget_failed_events WHERE organization_id = ?", orgId);
        jdbc.update("DELETE FROM shift_budget_consumptions WHERE allocation_id IN "
                + "(SELECT id FROM shift_budget_allocations WHERE organization_id = ?)", orgId);
        jdbc.update("DELETE FROM shift_budget_allocations WHERE organization_id = ?", orgId);
        jdbc.update("DELETE FROM shift_slots WHERE schedule_id IN (SELECT id FROM shift_schedules WHERE team_id = ?)", teamId);
        jdbc.update("DELETE FROM shift_schedules WHERE team_id = ?", teamId);
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        jdbc.update("DELETE FROM organizations WHERE id = ?", orgId);
    }

    @Test
    @DisplayName("AC01/12 batchとarchive listenerが同じ2消化を読んでも各1回だけ減算する")
    void 整合バッチと取消リスナーが競合しても二重減算しない() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<Integer> result;
        WaitSnapshot observed;
        try (Connection observer = observer(); Connection blocker = dataSource.getConnection()) {
            // P_S参照権限と実接続を先に検査し、環境不備と業務assertionのredを区別する。
            try (var query = observer.createStatement(); var rows = query.executeQuery(
                    "SELECT COUNT(*) FROM performance_schema.data_lock_waits")) {
                assertThat(rows.next()).isTrue();
            }
            blocker.setAutoCommit(false);
            long blockerConnectionId;
            try (var query = blocker.createStatement(); var rows = query.executeQuery("SELECT CONNECTION_ID()")) {
                assertThat(rows.next()).isTrue();
                blockerConnectionId = rows.getLong(1);
            }
            try {
                try (var lock = blocker.prepareStatement("SELECT id FROM shift_budget_allocations WHERE id = ? FOR UPDATE")) {
                    lock.setLong(1, fixture.allocationId());
                    try (var rows = lock.executeQuery()) { assertThat(rows.next()).isTrue(); }
                }
                result = executor.submit(batch::reconcileOrphanConsumptions);
                awaitLockWait(observer, "shift_budget_allocations", fixture.allocationId());
                assertThat(result.isDone()).isFalse();
                transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(
                        new ShiftArchivedEvent(fixture.shiftId(), teamId, null)));
                observed = awaitBothCancellationWaits(observer, blockerConnectionId);
            } finally {
                blocker.rollback();
            }
            assertThat(result.get(60, TimeUnit.SECONDS)).isGreaterThanOrEqualTo(2);
        } finally {
            executor.shutdown();
            assertThat(executor.awaitTermination(90, TimeUnit.SECONDS)).isTrue();
            awaitEventsFinished();
        }

        assertThat(amount()).as("別シフト30000円を残し、二重減算8400円を許さない: %s", observed)
                .isEqualByComparingTo(OTHER_SHIFT);
        assertThat(targetStatuses()).containsExactly("CANCELLED", "CANCELLED");
        assertThat(status(fixture.otherId())).isEqualTo("PLANNED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events "
                + "WHERE organization_id = ? AND event_type = 'CONSUMPTION_CANCEL' AND source_id = ?",
                Integer.class, orgId, fixture.shiftId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM audit_logs WHERE organization_id = ? "
                + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED' "
                + "AND JSON_UNQUOTE(JSON_EXTRACT(metadata, '$.shift_schedule_id')) = ?",
                Integer.class, orgId, fixture.shiftId().toString())).isEqualTo(1);
    }

    @Test
    @DisplayName("AC08 逐次再実行は0件、CONFIRMED・CANCELLED・削除済み・対象0件は不変（CMP-261021-0654 AC-8 AC-11 AC-12）")
    void 逐次重複取消と取消対象外は無作用() {
        Long zero = transactionTemplate.execute(tx -> saveConsumption(fixture.allocationId(),
                fixture.shiftId(), BigDecimal.ZERO, ShiftBudgetConsumptionStatus.PLANNED));
        List<Long> unchanged = transactionTemplate.execute(tx -> List.of(
                saveConsumption(fixture.allocationId(), fixture.shiftId(), BigDecimal.ZERO, ShiftBudgetConsumptionStatus.CONFIRMED),
                saveConsumption(fixture.allocationId(), fixture.shiftId(), BigDecimal.ZERO, ShiftBudgetConsumptionStatus.CANCELLED)));
        Long deleted = transactionTemplate.execute(tx -> {
            Long slot = slots.save(ShiftBudgetConsumptionCancelRaceTestFixture.slot(fixture.shiftId())).getId();
            return consumptions.save(ShiftBudgetConsumptionCancelRaceTestFixture.consumption(
                    fixture.allocationId(), fixture.shiftId(), slot, BigDecimal.ZERO,
                    ShiftBudgetConsumptionStatus.PLANNED).toBuilder().deletedAt(java.time.LocalDateTime.now()).build()).getId();
        });

        var untouchedBefore = jdbc.queryForList("SELECT * FROM shift_budget_consumptions "
                        + "WHERE id IN (?, ?, ?) ORDER BY id", unchanged.getFirst(), unchanged.getLast(), deleted);
        assertThat(consumptionService.cancelAllForShift(fixture.shiftId())).isEqualTo(3);
        assertThat(consumptionService.cancelAllForShift(fixture.shiftId())).isZero();
        assertThat(consumptionService.cancelAllForShift(Long.MIN_VALUE)).isZero();

        assertThat(amount()).isEqualByComparingTo(OTHER_SHIFT);
        assertThat(status(zero)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT cancel_reason FROM shift_budget_consumptions WHERE id = ?",
                String.class, zero)).isEqualTo("SHIFT_ARCHIVED");
        assertThat(jdbc.queryForObject("SELECT amount FROM shift_budget_consumptions WHERE id = ?",
                BigDecimal.class, zero)).isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(status(unchanged.getFirst())).isEqualTo("CONFIRMED");
        assertThat(status(unchanged.getLast())).isEqualTo("CANCELLED");
        assertThat(status(deleted)).isEqualTo("PLANNED");
        assertThat(jdbc.queryForList("SELECT * FROM shift_budget_consumptions "
                        + "WHERE id IN (?, ?, ?) ORDER BY id", unchanged.getFirst(), unchanged.getLast(), deleted))
                .as("CONFIRMED・CANCELLED・論理削除済み行は取消日時・理由・額を含む全列不変")
                .isEqualTo(untouchedBefore);
        assertThat(jdbc.queryForList("SELECT cancel_reason FROM shift_budget_consumptions WHERE shift_id = ? "
                + "AND deleted_at IS NULL AND cancel_reason IS NOT NULL", String.class, fixture.shiftId()))
                .containsExactly("SHIFT_ARCHIVED", "SHIFT_ARCHIVED", "SHIFT_ARCHIVED");
    }

    @Test
    @DisplayName("AC09/12 2件目の実SQL減算が失敗したら、先行分を含め消化と割当が同時rollbackする（CMP-261021-0654 AC-13）")
    void 減算途中失敗時は消化更新も全件巻き戻る() {
        String trigger = "cmp0717_cancel_" + fixture.allocationId();
        // 共通Hibernate schemaにはFlywayのCHECKが無い。対象IDの2件目減算だけを実DBで拒否する。
        jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE UPDATE ON shift_budget_allocations FOR EACH ROW "
                + "BEGIN IF OLD.id = " + fixture.allocationId() + " AND NEW.consumed_amount = 30000 "
                + "THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '0717 decrement rejected'; END IF; END");
        try {
            assertThatThrownBy(() -> consumptionService.cancelAllForShift(fixture.shiftId()))
                    .isInstanceOf(org.springframework.dao.DataAccessException.class)
                    .hasStackTraceContaining("0717 decrement rejected");
            assertThat(targetStatuses()).containsExactly("PLANNED", "PLANNED");
            assertThat(amount()).isEqualByComparingTo(TOTAL);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_consumptions WHERE shift_id = ? "
                    + "AND (cancelled_at IS NOT NULL OR cancel_reason IS NOT NULL)", Integer.class,
                    fixture.shiftId())).isZero();
        } finally {
            jdbc.execute("DROP TRIGGER " + trigger);
        }
        assertThat(consumptionService.cancelAllForShift(fixture.shiftId())).isEqualTo(2);
        assertThat(amount()).isEqualByComparingTo(OTHER_SHIFT);
    }

    @Test
    @DisplayName("AC09 同じ取消TXのmanaged消化はnativeCAS後のflushで元へ戻らない")
    void 同じ取消TXのmanaged消化はCAS後のflushで戻らない() {
        Long id = fixture.targetIds().getFirst();
        var cancelledAt = java.time.LocalDateTime.of(2026, 11, 6, 9, 0);
        BigDecimal cancelledAmount = transactionTemplate.execute(tx -> {
            var stale = consumptions.findById(id).orElseThrow();
            assertThat(em.contains(stale)).isTrue();
            BigDecimal value = stale.getAmount();
            assertThat(consumptions.cancelPlannedById(id, ShiftBudgetCancelReason.RE_PUBLISHED, cancelledAt)).isEqualTo(1);
            assertThat(em.contains(stale)).as("CASは古いPLANNED実体を同じTXのcontextから除く").isFalse();
            em.flush();
            var current = consumptions.findById(id).orElseThrow();
            assertThat(current).isNotSameAs(stale);
            assertThat(current.getStatus()).isEqualTo(ShiftBudgetConsumptionStatus.CANCELLED);
            assertThat(current.getCancelledAt()).isEqualTo(cancelledAt);
            assertThat(current.getCancelReason()).isEqualTo(ShiftBudgetCancelReason.RE_PUBLISHED);
            assertThat(allocations.decrementConsumedAmount(fixture.allocationId(), value)).isEqualTo(1);
            em.flush();
            return value;
        });
        assertThat(status(id)).isEqualTo("CANCELLED");
        assertThat(jdbc.queryForObject("SELECT cancelled_at FROM shift_budget_consumptions WHERE id = ?",
                java.time.LocalDateTime.class, id)).as("raw JDBCはUTC壁時計の格納値を返す")
                .isEqualTo(cancelledAt.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE)
                        .withZoneSameInstant(ZoneOffset.UTC).toLocalDateTime());
        assertThat(jdbc.queryForObject("SELECT cancel_reason FROM shift_budget_consumptions WHERE id = ?",
                String.class, id)).isEqualTo("RE_PUBLISHED");
        assertThat(amount()).isEqualByComparingTo(TOTAL.subtract(cancelledAmount));
    }

    @ParameterizedTest(name = "親={0} 論理削除={1} → {2}")
    @CsvSource({
            "ARCHIVED,   false, SHIFT_ARCHIVED",
            "ADJUSTING,  false, SHIFT_UNPUBLISHED",
            "COLLECTING, false, SHIFT_UNPUBLISHED",
            "DRAFT,      false, SHIFT_UNPUBLISHED",
            "PUBLISHED,  true,  SHIFT_DELETED",
            "ADJUSTING,  true,  SHIFT_DELETED",
            "COLLECTING, true,  SHIFT_DELETED",
            "DRAFT,      true,  SHIFT_DELETED",
            "ARCHIVED,   true,  SHIFT_DELETED"
    })
    @DisplayName("CMP-261021-0654 AC-4 取消理由は取消処理が親を読んだ時点の状態で決まる（論理削除済みは削除）")
    void 取消理由は親の状態で決まる(String status, boolean deleted, String expected) {
        jdbc.update("UPDATE shift_schedules SET status = ?, deleted_at = IF(?, NOW(), NULL) WHERE id = ?",
                status, deleted, fixture.shiftId());

        assertThat(consumptionService.cancelAllForShift(fixture.shiftId())).isEqualTo(2);

        assertThat(cancelReasons()).containsExactly(expected, expected);
        assertThat(amount()).isEqualByComparingTo(OTHER_SHIFT);
    }

    @Test
    @DisplayName("CMP-261021-0654 AC-14 解除・再公開の後に届いた旧世代のアーカイブイベントは、新世代のPLANNEDに触れない")
    void 遅れて届いた旧アーカイブは新世代に触れない() {
        jdbc.update("UPDATE shift_schedules SET status = 'PUBLISHED', publication_generation = 2 WHERE id = ?",
                fixture.shiftId());
        jdbc.update("UPDATE shift_budget_consumptions SET publication_generation = 2 WHERE shift_id = ?",
                fixture.shiftId());
        var before = jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id",
                fixture.shiftId());

        transactionTemplate.executeWithoutResult(tx -> eventPublisher.publish(
                new ShiftArchivedEvent(fixture.shiftId(), teamId, null, 1L)));
        awaitEventsFinished();

        assertThat(jdbc.queryForList("SELECT * FROM shift_budget_consumptions WHERE shift_id = ? ORDER BY id",
                fixture.shiftId())).isEqualTo(before);
        assertThat(amount()).isEqualByComparingTo(TOTAL);
    }

    @Test
    @DisplayName("CMP-261021-0654 AC-6 AC-11 複数組織・複数理由（0円を含む）の監査は、組織ごとの理由内訳の合計が件数に一致する")
    void 監査の理由内訳は組織ごとに件数と一致する() {
        jdbc.update("UPDATE shift_schedules SET status = 'PUBLISHED', publication_generation = 1 WHERE id = ?",
                fixture.shiftId());
        // 組織A: 旧世代1件（再公開）＋現世代で担当を外れた2件（うち1件は0円）
        jdbc.update("UPDATE shift_budget_consumptions SET publication_generation = 1 WHERE id = ?",
                fixture.targetIds().getLast());
        Long zero = transactionTemplate.execute(tx -> saveConsumption(fixture.allocationId(),
                fixture.shiftId(), BigDecimal.ZERO, ShiftBudgetConsumptionStatus.PLANNED));
        jdbc.update("UPDATE shift_budget_consumptions SET publication_generation = 1 WHERE id = ?", zero);
        // 組織B: 旧世代2件（再公開）
        Long otherOrgId = transactionTemplate.execute(tx -> {
            Long organization = TeamOrgFixtureHelper.insertOrganization(em, "0654組織B",
                    "o-" + UUID.randomUUID().toString().replace("-", "").substring(0, 20));
            Long allocationId = allocations.save(ShiftBudgetConsumptionCancelRaceTestFixture
                    .allocation(organization, teamId, FIRST.add(SECOND))).getId();
            saveConsumption(allocationId, fixture.shiftId(), FIRST, ShiftBudgetConsumptionStatus.PLANNED);
            saveConsumption(allocationId, fixture.shiftId(), SECOND, ShiftBudgetConsumptionStatus.PLANNED);
            return organization;
        });
        try {
            var outcome = consumptionService.cancelForShift(fixture.shiftId(), 1L);
            cancellationAuditService.recordCancelled(fixture.shiftId(), teamId, null, outcome, null);

            assertCancellationAudit(orgId, 3, Map.of("RE_PUBLISHED", 1, "USER_UNASSIGNED", 2));
            assertCancellationAudit(otherOrgId, 2, Map.of("RE_PUBLISHED", 2));
        } finally {
            awaitEventsFinished();
            jdbc.update("DELETE FROM audit_logs WHERE organization_id = ?", otherOrgId);
            jdbc.update("DELETE FROM shift_budget_consumptions WHERE allocation_id IN "
                    + "(SELECT id FROM shift_budget_allocations WHERE organization_id = ?)", otherOrgId);
            jdbc.update("DELETE FROM shift_budget_allocations WHERE organization_id = ?", otherOrgId);
            jdbc.update("DELETE FROM organizations WHERE id = ?", otherOrgId);
        }
    }

    private void assertCancellationAudit(Long organizationId, int count, Map<String, Integer> reasons) {
        await().atMost(LIMIT).untilAsserted(() -> {
            List<String> rows = jdbc.queryForList("SELECT metadata FROM audit_logs WHERE organization_id = ? "
                    + "AND event_type = 'SHIFT_BUDGET_CONSUMPTION_CANCELLED'", String.class, organizationId);
            assertThat(rows).hasSize(1);
            var metadata = new ObjectMapper().readTree(rows.getFirst());
            assertThat(metadata.path("shift_schedule_id").asLong()).isEqualTo(fixture.shiftId());
            assertThat(metadata.path("cancelled_count").asInt()).isEqualTo(count);
            assertThat(new ObjectMapper().convertValue(metadata.path("cancel_reasons"),
                    new TypeReference<Map<String, Integer>>() { })).isEqualTo(reasons);
        });
    }

    private List<String> cancelReasons() {
        return jdbc.queryForList("SELECT cancel_reason FROM shift_budget_consumptions WHERE id IN (?, ?) ORDER BY id",
                String.class, fixture.targetIds().getFirst(), fixture.targetIds().getLast());
    }

    private Long saveConsumption(Long allocationId, Long shiftId, BigDecimal value, ShiftBudgetConsumptionStatus state) {
        Long slotId = slots.save(ShiftBudgetConsumptionCancelRaceTestFixture.slot(shiftId)).getId();
        return consumptions.save(ShiftBudgetConsumptionCancelRaceTestFixture
                .consumption(allocationId, shiftId, slotId, value, state)).getId();
    }

    private Connection observer() throws SQLException {
        // 資格情報は専用Testcontainer fixtureのみ。共有devDBへ接続しない。
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
    }

    private void awaitLockWait(Connection observer, String table, Long id) {
        await().atMost(LIMIT).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
            // LOCK_DATA はページがバッファプールに無いと NULL になる。観測の直前に対象行を読み、ページを載せ直す。
            LockDataPageResidency.touch(observer, table, id);
            try (var query = observer.prepareStatement("""
                    SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                    JOIN performance_schema.data_locks l ON l.ENGINE = w.ENGINE
                     AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                    WHERE l.OBJECT_SCHEMA = ? AND l.OBJECT_NAME = ? AND l.INDEX_NAME = 'PRIMARY'
                     AND l.LOCK_TYPE = 'RECORD' AND l.LOCK_DATA = ?
                    """)) {
                query.setString(1, MYSQL.getDatabaseName());
                query.setString(2, table);
                query.setString(3, id.toString());
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).as("対象行の実DB lock wait: %s/%s", table, id).isPositive();
                }
            }
        });
    }

    /** 対象PKで待つ2つの取消TXを、待ち先のテーブルを固定せず観測する。 */
    private WaitSnapshot awaitBothCancellationWaits(Connection observer, long blockerConnectionId) {
        try {
            await().atMost(LIMIT).pollInterval(Duration.ofMillis(50)).untilAsserted(() -> {
                WaitSnapshot snapshot = cancellationWaits(observer, blockerConnectionId);
                assertThat(snapshot.waitingTransactions())
                        .as("対象PKで待つ異なる取消TX（blocker除外）: %s", snapshot.locks())
                        .isGreaterThanOrEqualTo(2);
            });
            return cancellationWaits(observer, blockerConnectionId);
        } catch (ConditionTimeoutException timeout) {
            WaitSnapshot snapshot;
            try {
                snapshot = cancellationWaits(observer, blockerConnectionId);
            } catch (SQLException failure) {
                throw new AssertionError("取消待機の診断SELECTが失敗", failure);
            }
            Integer failures = jdbc.queryForObject("SELECT COUNT(*) FROM shift_budget_failed_events "
                    + "WHERE organization_id = ? AND event_type = 'CONSUMPTION_CANCEL' AND source_id = ?",
                    Integer.class, orgId, fixture.shiftId());
            throw new AssertionError("取消待機の前提未成立: blocker_connection=" + blockerConnectionId
                    + ", snapshot=" + snapshot + ", cancel_failed_events=" + failures, timeout);
        } catch (SQLException failure) {
            throw new AssertionError("取消待機の診断SELECTが失敗", failure);
        }
    }

    private record WaitSnapshot(int waitingTransactions, List<String> locks) { }

    /**
     * 当fixtureの割当PK/消化2PK/親スケジュールPKのPRIMARY RECORD待機だけを取り出す。
     * 取消は最初に親スケジュール行を FOR UPDATE で取る（CMP-260909-2152 α とのロック順統一）ため、後続の取消TXは
     * 親PKで待つ。どちらで待っても「2つの取消TXが同時に進行中」という前提は同じ。
     */
    private WaitSnapshot cancellationWaits(Connection observer, long blockerConnectionId) throws SQLException {
        // 待機中に対象行のページが追い出されると LOCK_DATA が NULL になり、続いている待機が数えられない
        // （CMP-261212-0237）。観測の直前に 4 種の対象行を読み、ページを載せ直す。
        LockDataPageResidency.touch(observer, "shift_budget_allocations", fixture.allocationId());
        LockDataPageResidency.touch(observer, "shift_budget_consumptions",
                fixture.targetIds().getFirst(), fixture.targetIds().getLast());
        LockDataPageResidency.touch(observer, "shift_schedules", fixture.shiftId());
        try (var query = observer.prepareStatement("""
                SELECT w.REQUESTING_ENGINE_TRANSACTION_ID AS requesting_tx,
                       w.BLOCKING_ENGINE_TRANSACTION_ID AS blocking_tx,
                       request_thread.PROCESSLIST_ID AS requesting_connection,
                       l.OBJECT_NAME, l.INDEX_NAME, l.LOCK_DATA, l.LOCK_MODE
                FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l ON l.ENGINE = w.ENGINE
                 AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID
                JOIN performance_schema.threads request_thread ON request_thread.THREAD_ID = w.REQUESTING_THREAD_ID
                WHERE l.OBJECT_SCHEMA = ? AND l.INDEX_NAME = 'PRIMARY' AND l.LOCK_TYPE = 'RECORD'
                 AND request_thread.PROCESSLIST_ID <> ?
                 AND ((l.OBJECT_NAME = 'shift_budget_allocations' AND l.LOCK_DATA = ?)
                  OR (l.OBJECT_NAME = 'shift_budget_consumptions' AND l.LOCK_DATA IN (?, ?))
                  OR (l.OBJECT_NAME = 'shift_schedules' AND l.LOCK_DATA = ?))
                """)) {
            query.setString(1, MYSQL.getDatabaseName());
            query.setLong(2, blockerConnectionId);
            query.setString(3, fixture.allocationId().toString());
            query.setString(4, fixture.targetIds().getFirst().toString());
            query.setString(5, fixture.targetIds().getLast().toString());
            query.setString(6, fixture.shiftId().toString());
            var transactions = new HashSet<String>();
            var locks = new java.util.ArrayList<String>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String request = rows.getString("requesting_tx");
                    transactions.add(request);
                    locks.add("tx=" + request + "/connection=" + rows.getLong("requesting_connection")
                            + " -> blocking_tx=" + rows.getString("blocking_tx") + " "
                            + rows.getString("OBJECT_NAME") + "/" + rows.getString("INDEX_NAME") + "/"
                            + rows.getString("LOCK_DATA") + "/" + rows.getString("LOCK_MODE"));
                }
            }
            return new WaitSnapshot(transactions.size(), List.copyOf(locks));
        }
    }

    private void awaitEventsFinished() {
        await().atMost(LIMIT).until(() -> eventExecutor.getActiveCount() == 0
                && eventExecutor.getThreadPoolExecutor().getQueue().isEmpty());
    }

    private BigDecimal amount() {
        return jdbc.queryForObject("SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?",
                BigDecimal.class, fixture.allocationId());
    }

    private List<String> targetStatuses() {
        return jdbc.queryForList("SELECT status FROM shift_budget_consumptions WHERE id IN (?, ?) ORDER BY id",
                String.class, fixture.targetIds().getFirst(), fixture.targetIds().getLast());
    }

    private String status(Long id) {
        return jdbc.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?", String.class, id);
    }
}
