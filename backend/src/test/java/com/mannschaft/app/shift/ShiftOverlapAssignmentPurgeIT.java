package com.mannschaft.app.shift;

import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import com.mannschaft.app.shift.entity.ShiftOverlapAssignmentPurgeEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.entity.ShiftSwapRequestEntity;
import com.mannschaft.app.shift.repository.ShiftAssignmentRepository;
import com.mannschaft.app.shift.repository.ShiftOverlapAssignmentPurgeRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import com.mannschaft.app.shift.repository.ShiftSwapRequestRepository;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeService;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeService.PurgeSummary;
import com.mannschaft.app.shift.service.ShiftOverlapAssignmentPurgeService.RestoreSummary;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetProperties;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAssignmentRemovalService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.Mockito;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;

/**
 * CMP-261125-2115 AC-21〜26・AC-36・AC-37（マスター裁定 R2〜R4）— 既存の「同一シフト表内で時間が重なる割当」を片付ける
 * 一回きりの Java 処理 {@link ShiftOverlapAssignmentPurgeService} の契約テスト（試練 / red 先行。実 MySQL）。
 *
 * <h2>設計（試練が前提にする API）</h2>
 * <ul>
 *   <li>入口: {@code ShiftOverlapAssignmentPurgeService#purge(LocalDate today)}（起動時 Runner／管理バッチから呼ぶ。冪等）</li>
 *   <li>記録表: {@code shift_overlap_assignment_purges}（Entity {@link ShiftOverlapAssignmentPurgeEntity}・UUIDv7・
 *       UNIQUE(slot_id, user_id)）。重なりで負けた（slot, user）1 組につき 1 行</li>
 *   <li>復元: {@code restore()} は「いまの JSON に無ければ足す（足すときは重なり判定）」だけ。JSON を丸ごと上書きしない</li>
 * </ul>
 *
 * <p>本クラスはテストメソッドをトランザクションで包まない（処理が複数 TX・REQUIRES_NEW の Service を通るため）。
 * 所有行だけを後始末する。処理は DB 全体のシフト表を走査するため、検証は自分のフィクスチャの行だけに限る。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261125-2115 AC-21〜26/36/37: 既存の重なり割当の一回きり削除（実DB）")
class ShiftOverlapAssignmentPurgeIT extends AbstractMySqlIntegrationTest {

    /** 実行日（JST）。slot_date >= TODAY が「未来日」。 */
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 2);
    private static final LocalDate FUTURE = LocalDate.of(2026, 12, 10);
    private static final LocalDate PAST = LocalDate.of(2026, 11, 20);
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 10, 1, 10, 0);

    @Autowired
    private ShiftOverlapAssignmentPurgeService purgeService;
    @Autowired
    private ShiftOverlapAssignmentPurgeRepository purgeRepository;
    @Autowired
    private ShiftScheduleRepository scheduleRepository;
    @Autowired
    private ShiftSlotRepository slotRepository;
    @Autowired
    private ShiftAssignmentRepository assignmentRepository;
    @Autowired
    private ShiftSwapRequestRepository swapRepository;
    @Autowired
    private ShiftBudgetAllocationRepository allocationRepository;
    @Autowired
    private ShiftBudgetConsumptionRepository consumptionRepository;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    // 構成キーを増やさないため @TestPropertySource / @MockitoSpyBean は使わず、実行時にフラグ設定と spy 差し替えを行う（CMP-261111-0508 番人）
    @Autowired
    private ShiftBudgetProperties budgetProperties;
    @Autowired
    private ShiftBudgetAssignmentRemovalService removalService;
    @Autowired
    private ShiftBudgetConsumptionService realConsumptionService;

    private ShiftBudgetConsumptionService consumptionServiceSpy;
    private boolean oldBudgetEnabled;

    @BeforeEach
    void enableBudgetAndInstallSpy() {
        oldBudgetEnabled = budgetProperties.isEnabled();
        budgetProperties.setEnabled(true);
        consumptionServiceSpy = Mockito.mock(ShiftBudgetConsumptionService.class,
                org.mockito.AdditionalAnswers.delegatesTo(realConsumptionService)); // TX プロキシへ委譲し、既定は実処理
        ReflectionTestUtils.setField((Object) AopTestUtils.getUltimateTargetObject(removalService), "consumptionService",
                consumptionServiceSpy);
    }

    @AfterEach
    void restoreBudgetAndSpy() {
        ReflectionTestUtils.setField((Object) AopTestUtils.getUltimateTargetObject(removalService), "consumptionService",
                realConsumptionService);
        budgetProperties.setEnabled(oldBudgetEnabled);
    }

    private long u;
    private long v;
    private long w;
    /** 復元バッチを起動した操作者（SYSTEM_ADMIN の想定）。 */
    private long operator;
    private final List<Long> scheduleIds = new ArrayList<>();
    private final List<Long> allocationIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        long base = 700_000_000L + (System.nanoTime() % 1_000_000L) * 10;
        u = base + 1;
        v = base + 2;
        w = base + 3;
        operator = base + 9;
    }

    @AfterEach
    void tearDown() {
        if (!scheduleIds.isEmpty()) {
            String schedules = ids(scheduleIds);
            String slots = "(SELECT id FROM shift_slots WHERE schedule_id IN " + schedules + ")";
            jdbcTemplate.update("DELETE FROM shift_overlap_assignment_purges WHERE schedule_id IN " + schedules);
            jdbcTemplate.update("DELETE FROM shift_assignments WHERE slot_id IN " + slots);
            jdbcTemplate.update("DELETE FROM shift_swap_requests WHERE slot_id IN " + slots);
            jdbcTemplate.update("DELETE FROM shift_change_requests WHERE schedule_id IN " + schedules);
            jdbcTemplate.update("DELETE FROM shift_budget_consumptions WHERE shift_id IN " + schedules);
            jdbcTemplate.update("DELETE FROM todos WHERE linked_schedule_id IN " + schedules);
            jdbcTemplate.update("DELETE FROM shift_slots WHERE schedule_id IN " + schedules);
            jdbcTemplate.update("DELETE FROM shift_schedules WHERE id IN " + schedules);
        }
        if (!allocationIds.isEmpty()) {
            jdbcTemplate.update("DELETE FROM shift_budget_allocations WHERE id IN " + ids(allocationIds));
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-21・AC-22・AC-25: 残す側・外す側・記録・冪等
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-21/22/25 重なる組では先に割り当てた側（履歴CONFIRMEDの最小created_at）が残り、後の側が外れる。検出SQLが0件になり、記録表に1行残り、再実行しても変わらない")
    void AC_21_22_25_後から入った側が外れ記録され冪等() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        Long s1 = slot(schedule, FUTURE, 9, 12, List.of(u, v), T0);
        Long s2 = slot(schedule, FUTURE, 11, 14, List.of(u), T0);
        history(s1, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(s2, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        long versionBefore = versionOf(s2);
        String originalS2 = jsonOf(s2);

        PurgeSummary summary = purgeService.purge(TODAY);

        assertThat(summary.purgedPairs()).isGreaterThanOrEqualTo(1);
        assertThat(assignedOf(s1)).as("先に割り当てた側は残る").containsExactly(u, v);
        assertThat(assignedOf(s2)).as("後から入った側が外れる").isEmpty();
        assertThat(versionOf(s2)).as("FE の古い版を 409 で弾けるよう版が進む").isGreaterThan(versionBefore);
        assertThat(historyStatus(s2, u)).as("履歴は REVOKED").isEqualTo("REVOKED");
        assertThat(historyStatus(s1, u)).isEqualTo("CONFIRMED");
        assertThat(overlapCount(schedule)).as("AC-21 検出SQLは0件").isZero();

        ShiftOverlapAssignmentPurgeEntity record = purgeRepository.findBySlotIdAndUserId(s2, u).orElseThrow();
        assertThat(record.getId()).as("UUIDv7 を Java 側で採番").isNotNull();
        assertThat(record.getAction()).isEqualTo(ShiftOverlapPurgeAction.PURGED);
        assertThat(record.getScheduleId()).isEqualTo(schedule);
        assertThat(record.getScheduleStatus()).isEqualTo("PUBLISHED");
        assertThat(record.getKeptSlotId()).isEqualTo(s1);
        assertThat(record.getSlotDate()).isEqualTo(FUTURE);
        assertThat(record.getStartTime()).isEqualTo(LocalTime.of(11, 0));
        assertThat(record.getEndTime()).isEqualTo(LocalTime.of(14, 0));
        assertThat(record.isEndsNextDay()).isFalse();
        assertThat(ShiftAssignedUserIds.parse(record.getOriginalAssignedUserIds()))
                .as("外す前の JSON を復元用に残す").isEqualTo(ShiftAssignedUserIds.parse(originalS2));
        assertThat(purgeRowCount(schedule)).as("外した組だけが 1 行ずつ").isEqualTo(1);

        // 冪等: 再実行しても何も変わらない
        long versionAfter = versionOf(s2);
        java.util.UUID recordId = record.getId();
        PurgeSummary again = purgeService.purge(TODAY);
        assertThat(again.purgedPairs()).isZero();
        assertThat(purgeRowCount(schedule)).isEqualTo(1);
        assertThat(purgeRepository.findBySlotIdAndUserId(s2, u).orElseThrow().getId()).isEqualTo(recordId);
        assertThat(versionOf(s2)).isEqualTo(versionAfter);
        assertThat(assignedOf(s1)).containsExactly(u, v);
    }

    @Test
    @DisplayName("AC-22 履歴が無ければ枠のcreated_atで比べ、同じ時刻ならslot_idの小さい方が残る")
    void AC_22_履歴が無いときの割当時刻の代用とタイブレーク() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        // 枠の作成が早い側が残る
        Long early = slot(schedule, FUTURE, 9, 12, List.of(u), T0);
        Long late = slot(schedule, FUTURE, 11, 14, List.of(u), T0.plusHours(3));
        // 同じ時刻なら slot_id の小さい方が残る
        Long tieLow = slot(schedule, FUTURE.plusDays(1), 9, 12, List.of(v), T0);
        Long tieHigh = slot(schedule, FUTURE.plusDays(1), 11, 14, List.of(v), T0);

        purgeService.purge(TODAY);

        assertThat(assignedOf(early)).containsExactly(u);
        assertThat(assignedOf(late)).isEmpty();
        assertThat(assignedOf(tieLow)).containsExactly(v);
        assertThat(assignedOf(tieHigh)).isEmpty();
    }

    @Test
    @DisplayName("AC-22 割当時刻は REVOKED 以外の全履歴行で数える（PROPOSED だけでも数える・REVOKED は数えない）")
    void AC_22_割当時刻はREVOKED以外の履歴行で数える() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        // u: s1 は PROPOSED 行だけが古い（枠自体の作成は遅い）。s2 は CONFIRMED が新しい。→ s1 が先
        Long s1 = slot(schedule, FUTURE, 9, 12, List.of(u), T0.plusDays(5));
        Long s2 = slot(schedule, FUTURE, 11, 14, List.of(u), T0.plusDays(5));
        history(s1, u, ShiftAssignmentStatus.PROPOSED, T0.plusHours(1));
        history(s2, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        // v: t1 に古い REVOKED と新しい CONFIRMED。t2 の CONFIRMED は t1 の REVOKED より新しく CONFIRMED より古い。→ t2 が先
        Long t1 = slot(schedule, FUTURE.plusDays(1), 9, 12, List.of(v), T0.plusDays(5));
        Long t2 = slot(schedule, FUTURE.plusDays(1), 11, 14, List.of(v), T0.plusDays(5));
        history(t1, v, ShiftAssignmentStatus.REVOKED, T0.plusHours(1));
        history(t1, v, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(12));
        history(t2, v, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(6));

        purgeService.purge(TODAY);

        assertThat(assignedOf(s1)).as("PROPOSED 行も数える").containsExactly(u);
        assertThat(assignedOf(s2)).isEmpty();
        assertThat(assignedOf(t2)).as("REVOKED 行は数えない").containsExactly(v);
        assertThat(assignedOf(t1)).isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-23: 連鎖
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-23 連鎖（A-B と B-C が重なり A-C は重ならない）では、Bが最古でなければ B だけを外し A と C を残す")
    void AC_23_連鎖では中間のBだけが外れる() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        Long a = slot(schedule, FUTURE, 9, 12, List.of(u), T0);
        Long b = slot(schedule, FUTURE, 11, 14, List.of(u), T0);
        Long c = slot(schedule, FUTURE, 13, 16, List.of(u), T0);
        history(a, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(b, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2)); // B は最古でない
        history(c, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(3));

        purgeService.purge(TODAY);

        assertThat(assignedOf(a)).containsExactly(u);
        assertThat(assignedOf(b)).isEmpty();
        assertThat(assignedOf(c)).containsExactly(u);
        assertThat(purgeRowCount(schedule)).isEqualTo(1);
        assertThat(overlapCount(schedule)).isZero();
    }

    @Test
    @DisplayName("AC-23 前提の裏返し: Bが最古なら B を残し、A と C を外す")
    void AC_23_Bが最古ならAとCが外れる() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        Long a = slot(schedule, FUTURE, 9, 12, List.of(u), T0);
        Long b = slot(schedule, FUTURE, 11, 14, List.of(u), T0);
        Long c = slot(schedule, FUTURE, 13, 16, List.of(u), T0);
        history(a, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        history(b, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1)); // B が最古
        history(c, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(3));

        purgeService.purge(TODAY);

        assertThat(assignedOf(b)).containsExactly(u);
        assertThat(assignedOf(a)).isEmpty();
        assertThat(assignedOf(c)).isEmpty();
        assertThat(purgeRowCount(schedule)).isEqualTo(2);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-26・R3: 対象範囲
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("R3/AC-26 削除するのは未来日（slot_date >= 実行日）かつARCHIVED以外だけ。過去日・ARCHIVEDは削除せず記録だけ残す。実行日当日は未来日として削除")
    void R3_過去日とARCHIVEDは記録のみ() {
        Long published = schedule(ShiftScheduleStatus.PUBLISHED);
        Long archived = schedule(ShiftScheduleStatus.ARCHIVED);
        // 過去日（PUBLISHED）
        Long pastLow = slot(published, PAST, 9, 12, List.of(u), T0);
        Long pastHigh = slot(published, PAST, 11, 14, List.of(u), T0.plusHours(1));
        // 当日（PUBLISHED）→ 削除対象
        Long todayLow = slot(published, TODAY, 9, 12, List.of(v), T0);
        Long todayHigh = slot(published, TODAY, 11, 14, List.of(v), T0.plusHours(1));
        // 未来日だが ARCHIVED
        Long arcLow = slot(archived, FUTURE, 9, 12, List.of(w), T0);
        Long arcHigh = slot(archived, FUTURE, 11, 14, List.of(w), T0.plusHours(1));

        purgeService.purge(TODAY);

        assertThat(assignedOf(pastHigh)).as("過去日は削除しない").containsExactly(u);
        ShiftOverlapAssignmentPurgeEntity past = purgeRepository.findBySlotIdAndUserId(pastHigh, u).orElseThrow();
        assertThat(past.getAction()).isEqualTo(ShiftOverlapPurgeAction.RECORDED_ONLY);
        assertThat(past.getRecordedOnlyReason()).isEqualTo("PAST_DATE");
        assertThat(past.getKeptSlotId()).isEqualTo(pastLow);

        assertThat(assignedOf(todayHigh)).as("実行日当日は未来日として削除").isEmpty();
        assertThat(purgeRepository.findBySlotIdAndUserId(todayHigh, v).orElseThrow().getAction())
                .isEqualTo(ShiftOverlapPurgeAction.PURGED);
        assertThat(assignedOf(todayLow)).containsExactly(v);

        assertThat(assignedOf(arcHigh)).as("ARCHIVED は削除しない").containsExactly(w);
        ShiftOverlapAssignmentPurgeEntity arc = purgeRepository.findBySlotIdAndUserId(arcHigh, w).orElseThrow();
        assertThat(arc.getAction()).isEqualTo(ShiftOverlapPurgeAction.RECORDED_ONLY);
        assertThat(arc.getRecordedOnlyReason()).isEqualTo("ARCHIVED");
        assertThat(arc.getScheduleStatus()).isEqualTo("ARCHIVED");
        assertThat(assignedOf(arcLow)).containsExactly(w);

        // 記録のみの行は、後始末（履歴・予算消化・ToDo）にも触れない
        assertThat(arc.getAssignmentRowsRevoked() + arc.getSwapsCancelled() + arc.getChangeRequestsExpired()
                + arc.getConsumptionsCancelled() + arc.getTodosCancelled()).isZero();
    }

    @Test
    @DisplayName("AC-26 接するだけの組・別のシフト表の組・論理削除済みの枠やシフト表は対象にしない（記録も作らない）")
    void AC_26_対象外() {
        Long main = schedule(ShiftScheduleStatus.PUBLISHED);
        Long other = schedule(ShiftScheduleStatus.PUBLISHED);
        Long deletedSchedule = schedule(ShiftScheduleStatus.PUBLISHED);
        jdbcTemplate.update("UPDATE shift_schedules SET deleted_at = UTC_TIMESTAMP() WHERE id = ?", deletedSchedule);

        // 接するだけ
        Long touchA = slot(main, FUTURE, 9, 12, List.of(u), T0);
        Long touchB = slot(main, FUTURE, 12, 15, List.of(u), T0.plusHours(1));
        // 別のシフト表どうし（同じ人・重なる時刻）
        Long crossA = slot(main, FUTURE.plusDays(1), 9, 12, List.of(v), T0);
        Long crossB = slot(other, FUTURE.plusDays(1), 11, 14, List.of(v), T0.plusHours(1));
        // 論理削除済みの枠
        Long liveA = slot(main, FUTURE.plusDays(2), 9, 12, List.of(w), T0);
        Long deletedSlot = slot(main, FUTURE.plusDays(2), 11, 14, List.of(w), T0.plusHours(1));
        jdbcTemplate.update("UPDATE shift_slots SET deleted_at = UTC_TIMESTAMP() WHERE id = ?", deletedSlot);
        // 論理削除済みのシフト表
        Long delA = slot(deletedSchedule, FUTURE, 9, 12, List.of(u), T0);
        Long delB = slot(deletedSchedule, FUTURE, 11, 14, List.of(u), T0.plusHours(1));

        purgeService.purge(TODAY);

        assertThat(assignedOf(touchA)).containsExactly(u);
        assertThat(assignedOf(touchB)).containsExactly(u);
        assertThat(assignedOf(crossA)).containsExactly(v);
        assertThat(assignedOf(crossB)).containsExactly(v);
        assertThat(assignedOf(liveA)).containsExactly(w);
        assertThat(jsonOf(deletedSlot)).contains(String.valueOf(w));
        assertThat(assignedOf(delA)).containsExactly(u);
        assertThat(assignedOf(delB)).containsExactly(u);
        assertThat(purgeRowCount(main) + purgeRowCount(other) + purgeRowCount(deletedSchedule))
                .as("記録も作らない").isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-24・AC-36（R4）: 関連テーブルの後始末は正規の Service 経由
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-24/36 外した組の後始末: 履歴REVOKED・交代依頼CANCELLED・変更依頼EXPIRED・PLANNED消化の取消（consumed_amount整合）・個人ToDo CANCELLED。CONFIRMED消化は触らず件数を記録")
    void AC_24_36_外した組の後始末() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        Long allocation = allocation(new BigDecimal("25000.00"));
        // u: s1 を残し s2 を外す。v: t1 を残し t2 を外す（v の消化は CONFIRMED）。
        Long s1 = slot(schedule, FUTURE, 9, 12, List.of(u), T0);
        Long s2 = slot(schedule, FUTURE, 11, 14, List.of(u), T0);
        Long t1 = slot(schedule, FUTURE.plusDays(1), 9, 12, List.of(v), T0);
        Long t2 = slot(schedule, FUTURE.plusDays(1), 11, 14, List.of(v), T0);
        history(s1, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(s2, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        history(t1, v, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(t2, v, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));

        Long swapPending = swap(s2, u, v, SwapRequestStatus.PENDING);       // 申請者 u → CANCELLED
        Long swapAcceptedByU = swap(s2, v, u, SwapRequestStatus.ACCEPTED);  // 受諾側が u → 触らない
        Long swapApproved = swap(s2, u, w, SwapRequestStatus.APPROVED);     // 終状態 → 触らない
        Long changeOpen = changeRequest(schedule, s2, u, "OPEN");           // → EXPIRED
        Long changeOther = changeRequest(schedule, s2, w, "OPEN");          // 別人 → 触らない

        Long plannedU = consumption(allocation, schedule, s2, u, new BigDecimal("10000.00"),
                ShiftBudgetConsumptionStatus.PLANNED);
        Long plannedKeep = consumption(allocation, schedule, s1, u, new BigDecimal("10000.00"),
                ShiftBudgetConsumptionStatus.PLANNED);
        Long confirmedV = consumption(allocation, schedule, t2, v, new BigDecimal("5000.00"),
                ShiftBudgetConsumptionStatus.CONFIRMED);
        Long todoOpen = todo(schedule, s2, u, "OPEN");
        Long todoProgress = todo(schedule, s2, u, "IN_PROGRESS");
        // 同じ枠の別の人の ToDo は触らない（w は s2 の担当ではないが、枠に紐づく別人の ToDo として置く）
        Long todoOther = todo(schedule, s2, w, "OPEN");
        Long todoKept = todo(schedule, s1, u, "OPEN");
        assertConsumedInvariant(allocation);

        purgeService.purge(TODAY);

        assertThat(historyStatus(s2, u)).isEqualTo("REVOKED");
        assertThat(historyStatus(t2, v)).isEqualTo("REVOKED");
        assertThat(swapStatus(swapPending)).isEqualTo("CANCELLED");
        assertThat(swapStatus(swapAcceptedByU)).as("受諾側は触らない").isEqualTo("ACCEPTED");
        assertThat(swapStatus(swapApproved)).as("終状態は触らない").isEqualTo("APPROVED");
        assertThat(changeStatus(changeOpen)).isEqualTo("EXPIRED");
        assertThat(changeStatus(changeOther)).isEqualTo("OPEN");

        assertThat(consumptionStatus(plannedU)).isEqualTo("CANCELLED");
        assertThat(consumptionCancelReason(plannedU)).isEqualTo("USER_UNASSIGNED");
        assertThat(consumptionStatus(plannedKeep)).as("残した側は触らない").isEqualTo("PLANNED");
        assertThat(consumptionStatus(confirmedV)).as("締め済みは触らない").isEqualTo("CONFIRMED");
        assertThat(consumedAmount(allocation)).as("取消した 10000 だけ減算").isEqualByComparingTo("15000.00");
        assertConsumedInvariant(allocation);

        assertThat(todoStatus(todoOpen)).isEqualTo("CANCELLED");
        assertThat(todoStatus(todoProgress)).isEqualTo("CANCELLED");
        assertThat(todoStatus(todoOther)).isEqualTo("OPEN");
        assertThat(todoStatus(todoKept)).isEqualTo("OPEN");

        ShiftOverlapAssignmentPurgeEntity ru = purgeRepository.findBySlotIdAndUserId(s2, u).orElseThrow();
        assertThat(ru.getAssignmentRowsRevoked()).isEqualTo(1);
        assertThat(ru.getSwapsCancelled()).isEqualTo(1);
        assertThat(ru.getChangeRequestsExpired()).isEqualTo(1);
        assertThat(ru.getConsumptionsCancelled()).isEqualTo(1);
        assertThat(ru.getConsumptionsConfirmedLeft()).isZero();
        assertThat(ru.getTodosCancelled()).isEqualTo(2);
        ShiftOverlapAssignmentPurgeEntity rv = purgeRepository.findBySlotIdAndUserId(t2, v).orElseThrow();
        assertThat(rv.getConsumptionsCancelled()).isZero();
        assertThat(rv.getConsumptionsConfirmedLeft()).as("締め済みの件数を記録").isEqualTo(1);

        // 再実行しても二重に減算しない
        purgeService.purge(TODAY);
        assertThat(consumedAmount(allocation)).isEqualByComparingTo("15000.00");
        assertConsumedInvariant(allocation);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC-37: 復元
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-37 復元は「いまのJSONに無ければ足す」だけ。削除後に加わった別の人を消さず、重なりが残る間は足さない")
    void AC_37_復元は削除後の変更を壊さない() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        Long s1 = slot(schedule, FUTURE, 9, 12, List.of(u), T0);
        Long s2 = slot(schedule, FUTURE, 11, 14, List.of(u), T0);
        history(s1, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(s2, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        purgeService.purge(TODAY);
        assertThat(assignedOf(s2)).isEmpty();

        // 削除後の変更: s2 に別の人 v が加わった（丸ごと上書きされたら消える）
        setAssigned(s2, List.of(v));

        // u の重なり（s1）が残る間は、足すと重なりが復活するので足さない
        RestoreSummary blocked = purgeService.restore(operator, TODAY);
        assertThat(blocked.skippedOverlap()).isGreaterThanOrEqualTo(1);
        assertThat(assignedOf(s2)).as("重なるなら足さない").containsExactly(v);

        // s1 から u が外れた後なら、足せる。v は消えない。
        setAssigned(s1, List.of());
        RestoreSummary restored = purgeService.restore(operator, TODAY);
        assertThat(restored.restoredPairs()).isGreaterThanOrEqualTo(1);
        assertThat(assignedOf(s2)).as("JSON を丸ごと上書きしない").containsExactlyInAnyOrder(v, u);
        assertThat(purgeRepository.findBySlotIdAndUserId(s2, u).orElseThrow().getRestoredAt())
                .as("復元した日時を記録").isNotNull();

        // 冪等: もう一度復元しても足されず、すでにいる人として扱う
        RestoreSummary again = purgeService.restore(operator, TODAY);
        assertThat(again.restoredPairs()).isZero();
        assertThat(assignedOf(s2)).containsExactlyInAnyOrder(v, u);
    }

    @Test
    @DisplayName("AC-37 すでに戻っている人（手動で再割当済み）は重複して足さない")
    void AC_37_すでにいる人は足さない() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        Long s1 = slot(schedule, FUTURE, 9, 12, List.of(u), T0);
        Long s2 = slot(schedule, FUTURE, 11, 14, List.of(u), T0);
        history(s1, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(s2, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        purgeService.purge(TODAY);
        setAssigned(s1, List.of());
        setAssigned(s2, List.of(u));

        RestoreSummary summary = purgeService.restore(operator, TODAY);

        assertThat(summary.skippedAlreadyAssigned()).isGreaterThanOrEqualTo(1);
        assertThat(assignedOf(s2)).containsExactly(u);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分差し戻し（重大 1）: 後始末の失敗は完了にせず、再実行で回収する
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("重大1 予算消化の取消が失敗したら aftermath_completed_at を埋めず、Summary に失敗を数える。再実行で回収して完了にする")
    void 取消失敗は完了にならず再実行で回収される() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        Long allocation = allocation(new BigDecimal("10000.00"));
        Long s1 = slot(schedule, FUTURE, 9, 12, List.of(u), T0);
        Long s2 = slot(schedule, FUTURE, 11, 14, List.of(u), T0);
        history(s1, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(s2, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        Long plannedU = consumption(allocation, schedule, s2, u, new BigDecimal("10000.00"),
                ShiftBudgetConsumptionStatus.PLANNED);
        doThrow(new IllegalStateException("予算側の一時障害"))
                .when(consumptionServiceSpy).cancelSingleConsumption(eq(s2), eq(u), any());

        PurgeSummary first = purgeService.purge(TODAY);

        assertThat(assignedOf(s2)).as("割当は外れる（枠の TX はコミット済み）").isEmpty();
        assertThat(first.aftermathFailedPairs()).as("失敗を数える").isGreaterThanOrEqualTo(1);
        assertThat(first.hasFailures()).isTrue();
        assertThat(purgeRepository.findBySlotIdAndUserId(s2, u).orElseThrow().getAftermathCompletedAt())
                .as("失敗した組は完了にしない").isNull();
        assertThat(consumptionStatus(plannedU)).isEqualTo("PLANNED");
        assertConsumedInvariant(allocation);

        Mockito.reset(consumptionServiceSpy);
        PurgeSummary second = purgeService.purge(TODAY);

        assertThat(second.aftermathFailedPairs()).isZero();
        ShiftOverlapAssignmentPurgeEntity record = purgeRepository.findBySlotIdAndUserId(s2, u).orElseThrow();
        assertThat(record.getAftermathCompletedAt()).as("再実行で完了にする").isNotNull();
        assertThat(record.getConsumptionsCancelled()).isEqualTo(1);
        assertThat(consumptionStatus(plannedU)).isEqualTo("CANCELLED");
        assertThat(consumedAmount(allocation)).isEqualByComparingTo("0.00");
        assertConsumedInvariant(allocation);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 検分差し戻し（軽微）: 復元は ARCHIVED・過去日に戻さず、割当者はバッチの操作者
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("復元: 履歴の割当者は本人ではなく、復元バッチを起動した操作者")
    void 復元の割当者は操作者() {
        Long schedule = schedule(ShiftScheduleStatus.PUBLISHED);
        Long s1 = slot(schedule, FUTURE, 9, 12, List.of(u), T0);
        Long s2 = slot(schedule, FUTURE, 11, 14, List.of(u), T0);
        history(s1, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(s2, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        purgeService.purge(TODAY);
        setAssigned(s1, List.of());

        RestoreSummary summary = purgeService.restore(operator, TODAY);

        assertThat(summary.restoredPairs()).isGreaterThanOrEqualTo(1);
        assertThat(assignedOf(s2)).containsExactly(u);
        Long assignedBy = jdbcTemplate.queryForObject(
                "SELECT assigned_by FROM shift_assignments WHERE slot_id = ? AND user_id = ? ORDER BY id DESC LIMIT 1",
                Long.class, s2, u);
        assertThat(assignedBy).as("本人ではなく操作者").isEqualTo(operator);
    }

    @Test
    @DisplayName("復元: ARCHIVED のシフト表・過去日の枠には戻さず、件数を数える（未復元のまま残す）")
    void 復元はARCHIVEDと過去日に戻さない() {
        Long archived = schedule(ShiftScheduleStatus.PUBLISHED);
        Long a1 = slot(archived, FUTURE, 9, 12, List.of(u), T0);
        Long a2 = slot(archived, FUTURE, 11, 14, List.of(u), T0);
        history(a1, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(a2, u, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        Long past = schedule(ShiftScheduleStatus.PUBLISHED);
        Long p1 = slot(past, FUTURE, 9, 12, List.of(v), T0);
        Long p2 = slot(past, FUTURE, 11, 14, List.of(v), T0);
        history(p1, v, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(1));
        history(p2, v, ShiftAssignmentStatus.CONFIRMED, T0.plusHours(2));
        purgeService.purge(TODAY);
        // 重なりを解いて「戻せる」状態にしたうえで、片方は ARCHIVED に、もう片方は実行日を過ぎた後に復元する
        setAssigned(a1, List.of());
        setAssigned(p1, List.of());
        jdbcTemplate.update("UPDATE shift_schedules SET status = 'ARCHIVED' WHERE id = ?", archived);

        RestoreSummary summary = purgeService.restore(operator, FUTURE.plusDays(1));

        assertThat(summary.skippedNotRestorable()).as("ARCHIVED と過去日の 2 組").isGreaterThanOrEqualTo(2);
        assertThat(assignedOf(a2)).as("ARCHIVED には戻さない").isEmpty();
        assertThat(assignedOf(p2)).as("過去日には戻さない").isEmpty();
        assertThat(purgeRepository.findBySlotIdAndUserId(a2, u).orElseThrow().getRestoredAt()).isNull();
        assertThat(purgeRepository.findBySlotIdAndUserId(p2, v).orElseThrow().getRestoredAt()).isNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ・検査
    // ═════════════════════════════════════════════════════════════════════

    private Long schedule(ShiftScheduleStatus status) {
        Long id = scheduleRepository.save(ShiftScheduleEntity.builder()
                .teamId(1_000_000_000L + scheduleIds.size())
                .title("AC21 重なり削除")
                .periodType(ShiftPeriodType.MONTHLY)
                .startDate(LocalDate.of(2026, 11, 1))
                .endDate(LocalDate.of(2026, 12, 31))
                .status(status)
                .publishedAt(status == ShiftScheduleStatus.DRAFT ? null : LocalDateTime.of(2026, 10, 20, 10, 0))
                .createdBy(u)
                .build()).getId();
        scheduleIds.add(id);
        return id;
    }

    private Long slot(Long schedule, LocalDate date, int startHour, int endHour, List<Long> assigned,
                      LocalDateTime createdAt) {
        Long id = slotRepository.save(ShiftSlotEntity.builder()
                .scheduleId(schedule).slotDate(date)
                .startTime(LocalTime.of(startHour, 0)).endTime(LocalTime.of(endHour, 0))
                .requiredCount(5)
                .assignedUserIds(ShiftAssignedUserIds.serialize(new ArrayList<>(assigned)))
                .build()).getId();
        jdbcTemplate.update("UPDATE shift_slots SET created_at = ?, updated_at = ? WHERE id = ?",
                createdAt, createdAt, id);
        return id;
    }

    private void history(Long slot, long user, ShiftAssignmentStatus status, LocalDateTime at) {
        Long id = assignmentRepository.save(ShiftAssignmentEntity.builder()
                .slotId(slot).userId(user).runId(null).status(status).assignedBy(u).note("AC21").build()).getId();
        jdbcTemplate.update("UPDATE shift_assignments SET created_at = ?, updated_at = ? WHERE id = ?", at, at, id);
    }

    private Long swap(Long slot, long requester, long accepter, SwapRequestStatus status) {
        return swapRepository.save(ShiftSwapRequestEntity.builder()
                .slotId(slot).requesterId(requester).accepterId(accepter).status(status).reason("AC24").build()).getId();
    }

    private Long changeRequest(Long schedule, Long slot, long requestedBy, String status) {
        jdbcTemplate.update("INSERT INTO shift_change_requests (schedule_id, slot_id, request_type, status, "
                + "requested_by, reason, version, created_at, updated_at) "
                + "VALUES (?, ?, 'INDIVIDUAL_SWAP', ?, ?, 'AC24 変更依頼', 0, NOW(), NOW())",
                schedule, slot, status, requestedBy);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM shift_change_requests WHERE schedule_id = ? AND slot_id = ? AND requested_by = ? "
                        + "ORDER BY id DESC LIMIT 1", Long.class, schedule, slot, requestedBy);
    }

    private Long allocation(BigDecimal consumed) {
        Long id = allocationRepository.save(ShiftBudgetAllocationEntity.builder()
                .organizationId(2_000_000_000L + allocationIds.size()).teamId(null)
                .fiscalYearId(9001L).budgetCategoryId(9002L)
                .periodStart(LocalDate.of(2026, 12, 1)).periodEnd(LocalDate.of(2026, 12, 31))
                .allocatedAmount(new BigDecimal("500000.00")).consumedAmount(consumed)
                .confirmedAmount(BigDecimal.ZERO).currency("JPY").createdBy(u).version(0L).build()).getId();
        allocationIds.add(id);
        return id;
    }

    private Long consumption(Long allocation, Long schedule, Long slot, long user, BigDecimal amount,
                             ShiftBudgetConsumptionStatus status) {
        return consumptionRepository.save(ShiftBudgetConsumptionEntity.builder()
                .allocationId(allocation).shiftId(schedule).slotId(slot).userId(user)
                // α（CMP-260909-2152）で work_date は NOT NULL。勤務日は枠の slot_date
                .workDate(slotRepository.findById(slot).orElseThrow().getSlotDate())
                .hourlyRateSnapshot(new BigDecimal("1250.00")).hours(new BigDecimal("8.00"))
                .amount(amount).currency("JPY").status(status).recordedAt(LocalDateTime.now()).build()).getId();
    }

    /** 公開時の自動作成（ShiftToTaskService）と同じ形の個人 ToDo。 */
    private Long todo(Long schedule, Long slot, long user, String status) {
        jdbcTemplate.update("INSERT INTO todos (scope_type, scope_id, milestone_locked, position, depth, "
                + "title, status, priority, linked_schedule_id, linked_shift_slot_id, "
                + "progress_rate, progress_manual, created_by, sort_order, created_at, updated_at) "
                + "VALUES ('PERSONAL', ?, 0, 0, 0, 'AC24 シフト勤務', ?, 'MEDIUM', ?, ?, 0, 0, ?, 0, NOW(), NOW())",
                user, status, schedule, slot, u);
        return jdbcTemplate.queryForObject(
                "SELECT id FROM todos WHERE linked_shift_slot_id = ? AND scope_id = ? AND status = ? "
                        + "ORDER BY id DESC LIMIT 1", Long.class, slot, user, status);
    }

    private void setAssigned(Long slot, List<Long> users) {
        jdbcTemplate.update("UPDATE shift_slots SET assigned_user_ids = ?, version = version + 1 WHERE id = ?",
                users.isEmpty() ? null : ShiftAssignedUserIds.serialize(new ArrayList<>(users)), slot);
    }

    private List<Long> assignedOf(Long slot) {
        return ShiftAssignedUserIds.parse(jsonOf(slot));
    }

    private String jsonOf(Long slot) {
        return jdbcTemplate.queryForObject("SELECT assigned_user_ids FROM shift_slots WHERE id = ?", String.class, slot);
    }

    private long versionOf(Long slot) {
        return jdbcTemplate.queryForObject("SELECT version FROM shift_slots WHERE id = ?", Long.class, slot);
    }

    private String historyStatus(Long slot, long user) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM shift_assignments WHERE slot_id = ? AND user_id = ? ORDER BY id DESC LIMIT 1",
                String.class, slot, user);
    }

    private String swapStatus(Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM shift_swap_requests WHERE id = ?", String.class, id);
    }

    private String changeStatus(Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM shift_change_requests WHERE id = ?", String.class, id);
    }

    private String consumptionStatus(Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM shift_budget_consumptions WHERE id = ?", String.class, id);
    }

    private String consumptionCancelReason(Long id) {
        return jdbcTemplate.queryForObject(
                "SELECT cancel_reason FROM shift_budget_consumptions WHERE id = ?", String.class, id);
    }

    private String todoStatus(Long id) {
        return jdbcTemplate.queryForObject("SELECT status FROM todos WHERE id = ?", String.class, id);
    }

    private BigDecimal consumedAmount(Long allocation) {
        return jdbcTemplate.queryForObject(
                "SELECT consumed_amount FROM shift_budget_allocations WHERE id = ?", BigDecimal.class, allocation);
    }

    /** AC-36: allocation.consumed_amount == 有効な（CANCELLED でない）消化行の合計。 */
    private void assertConsumedInvariant(Long allocation) {
        BigDecimal sum = jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(amount), 0) FROM shift_budget_consumptions "
                        + "WHERE allocation_id = ? AND status <> 'CANCELLED' AND deleted_at IS NULL",
                BigDecimal.class, allocation);
        assertThat(consumedAmount(allocation)).as("consumed_amount と有効な消化行の合計")
                .isEqualByComparingTo(sum);
    }

    private int purgeRowCount(Long schedule) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM shift_overlap_assignment_purges WHERE schedule_id = ?", Integer.class, schedule);
    }

    /** 陣立て書 §6.2 の検出 SQL（半開区間・同じシフト表内・生きている枠とシフト表のみ）の件数。 */
    private int overlapCount(Long schedule) {
        return jdbcTemplate.queryForObject("""
                WITH au AS (
                  SELECT s.id AS slot_id, s.schedule_id, jt.user_id,
                         TIMESTAMP(s.slot_date, s.start_time) AS st,
                         TIMESTAMP(s.slot_date, s.end_time)
                           + INTERVAL IF(s.ends_next_day OR s.end_time <= s.start_time, 1, 0) DAY AS en
                  FROM shift_slots s
                  JOIN shift_schedules sc ON sc.id = s.schedule_id AND sc.deleted_at IS NULL
                  JOIN JSON_TABLE(s.assigned_user_ids, '$[*]' COLUMNS (user_id BIGINT UNSIGNED PATH '$')) jt
                  WHERE s.deleted_at IS NULL AND JSON_TYPE(s.assigned_user_ids) = 'ARRAY'
                    AND s.schedule_id = ?)
                SELECT COUNT(*) FROM au a JOIN au b
                  ON a.schedule_id = b.schedule_id AND a.user_id = b.user_id
                 AND a.slot_id < b.slot_id AND a.st < b.en AND b.st < a.en
                """, Integer.class, schedule);
    }

    private static String ids(List<Long> values) {
        return values.stream().map(String::valueOf).collect(Collectors.joining(",", "(", ")"));
    }
}
