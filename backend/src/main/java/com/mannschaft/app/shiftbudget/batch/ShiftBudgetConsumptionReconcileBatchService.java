package com.mannschaft.app.shiftbudget.batch;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.admin.service.FeatureFlagService;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAssignmentRemovalService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetCancellationAuditService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetConsumptionService;
import com.mannschaft.app.todo.service.ShiftScheduleTodoArchiveService;
import com.mannschaft.app.todo.service.ShiftSlotTodoCancelService;
import com.mannschaft.app.todo.service.ShiftSlotTodoCreateService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CMP-260909-1445 — シフト予算消化の整合バッチ（孤児 PLANNED 消化の収束）。
 *
 * <h2>何を直すバッチか</h2>
 * <p>「シフトが ARCHIVED もしくは論理削除済みなのに PLANNED 消化が残っている」行を孤児とみなし、
 * {@code ShiftBudgetConsumptionService#cancelOrphansForShift}（取消の共通経路）で CANCELLED 化して
 * {@code allocation.consumed_amount} を減算する。公開中のシフトでは論理削除された勤務枠の消化だけを取り消し、有効な枠の消化
 * （機能 OFF 組織の旧世代 PLANNED を含む）には触れない。締め待ち（PREPARED）で遅延登録済みの孤児は候補に選び直さない
 * （CMP-260909-2152 r18）。</p>
 *
 * <p><b>原因系に依らず状態が収束することが眼目である</b>（殿の御裁可）。この一本で以下がすべて救われる:</p>
 * <ul>
 *   <li>是正前に手動アーカイブ・論理削除で取り残された既存の消化</li>
 *   <li>{@code ShiftBudgetConsumptionCancelListener} が失敗した場合の取りこぼし
 *       （{@code @Async} + {@code AFTER_COMMIT} ゆえ例外は握られてログに残るだけで、
 *       業務トランザクションは既にコミット済み）</li>
 *   <li>将来「シフトを閉じる」経路が新設され、イベント発行を書き忘れた場合</li>
 * </ul>
 *
 * <p>Flyway で直接 UPDATE しないのは、消化行の {@code status} 更新と
 * {@code allocation.consumed_amount} の減算が対になっており、SQL に同じ計算を二重実装すること
 * になるうえ監査ログも残らないため（殿の御裁可）。</p>
 *
 * <h2>割当を外された人の取りこぼし（CMP-261125-2115 検分差し戻し 重大 1）</h2>
 * <p>同じ夜の流れで、もう 1 種類の取りこぼしも収束させる。シフト表が生きていて ARCHIVED でないのに、
 * <b>割当 JSON にいない人の PLANNED 消化</b>と、<b>担当していない人の、枠に紐づいた未完了（OPEN / IN_PROGRESS）の
 * 個人 ToDo</b> が残っている状態である。実行時の割当解除の後始末（{@code ShiftAssignmentRemovedListener}）は
 * {@code @Async("event-pool")} + {@code AFTER_COMMIT} で、例外はログに残るだけ、{@code event-pool}（キュー 100・
 * AbortPolicy）が溢れればイベント自体が捨てられる。重なり削除バッチの後始末も失敗しうる。ここで拾えば、原因系に
 * 依らず最終的に整合する。</p>
 * <ul>
 *   <li>予算消化: {@link #reconcileUnassignedPlannedConsumptions()}。{@code ShiftBudgetAssignmentRemovalService} 経由で
 *       {@code ShiftBudgetConsumptionService} が取り消す（{@code consumed_amount} の減算と同一 TX・監査ログ
 *       {@code source=RECONCILE_UNASSIGNED}・閾値の再評価）。取消の TX で枠の行を共有ロックしてから、いまも割当 JSON に
 *       いないことを確かめるので、検出後に戻された人の消化は消さない。CONFIRMED（締め済み）は触らない</li>
 *   <li>ToDo: {@link #reconcileUnassignedShiftSlotTodos()}。ToDo ドメインの {@code ShiftSlotTodoCancelService} が
 *       {@code TodoEntity#changeStatus} で CANCELLED にする。ToDo ドメインには整合バッチの置き場が無いため、
 *       割当解除の後始末と対になる本バッチの流れで扱う（予算消化と ToDo は同じ後始末部品
 *       {@code ShiftAssignmentRemovalAftermathService} が対で扱っている）</li>
 * </ul>
 * <p>対象の範囲は既存の孤児整合と相補的にする: こちらは「生存して ARCHIVED でないシフト表の、生存している枠」だけ
 * （ARCHIVED・論理削除済みのシフト表は上の孤児整合と {@code ShiftScheduleTodoArchiveService} が扱う）。
 * PLANNED は締め前の月にしか残らないので、締め済みの月には触れない。</p>
 *
 * <h2>手動起動口</h2>
 * <p>{@link BatchEndpoint} を付与しているため、既存の汎用バッチキック API
 * {@code POST /api/v1/system-admin/batch/shift-budget-consumption-reconcile/trigger}
 * （SYSTEM_ADMIN 限定）から今すぐ撃てる。専用エンドポイントを新設せず既存の型に倣うことで、
 * 認可・実行ログ・二重起動防御（ShedLock 事前判定）をそのまま享受する。</p>
 *
 * <h2>トランザクション境界</h2>
 * <p>本メソッドに {@code @Transactional} は付けない。{@code cancelAllForShift} が
 * {@code REQUIRES_NEW} で 1 シフトずつ独立にコミットするため、1 件の失敗が他シフトの
 * 修復を巻き戻さない。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftBudgetConsumptionReconcileBatchService {

    /** 1 回の実行で扱うシフト件数の上限。残りは次回実行が拾う（バッチは冪等）。 */
    static final int BATCH_SIZE = 200;

    /** 割当を外された人の取りこぼしを 1 回の実行で扱う組（ToDo は件数）の上限。残りは次回実行が拾う。 */
    static final int UNASSIGNED_BATCH_SIZE = 500;

    /** シフト機能のフィーチャーフラグ（公開時の ToDo 作成 Listener のゲートと同じキー）。 */
    private static final String SHIFT_FEATURE_KEY = "FEATURE_SHIFT_ENABLED";

    private final ShiftBudgetConsumptionRepository consumptionRepository;
    private final ShiftBudgetConsumptionService consumptionService;
    private final AuditLogService auditLogService;
    private final ShiftBudgetAssignmentRemovalService assignmentRemovalService;
    private final ShiftSlotTodoCancelService shiftSlotTodoCancelService;
    private final ShiftSlotTodoCreateService shiftSlotTodoCreateService;
    private final FeatureFlagService featureFlagService;
    private final ShiftScheduleTodoArchiveService shiftScheduleTodoArchiveService;

    /**
     * 毎日 AM 3:30（JST）に実行。自動アーカイブバッチ（03:00）の直後に置き、
     * 同じ夜のうちに取りこぼしが収束するようにしてある。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "予算残高の整合を回復するバッチであり、止めると割当が恒久的に削除不能なまま残る。検知・修復のみで再開後に同じ孤児条件で拾い直せるため常時実行とする")
    @BatchEndpoint(name = "shift-budget-consumption-reconcile",
            description = "ARCHIVED / 論理削除済みシフトに残った PLANNED 消化と、割当を外された人に残った PLANNED 消化・"
                    + "枠連動の個人ToDoを取り消して整合させる")
    @Scheduled(cron = "0 30 3 * * *", zone = "Asia/Tokyo")
    @SchedulerLock(name = "shift_budget_consumption_reconcile",
            lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    public void runReconcile() {
        // 戻り値は void のまま（ShedLock は primitive を返すメソッドをロックできない）。件数は各メソッドのログに残す。
        // 5 つは独立。1 つが例外で止まっても残りは走らせ、最後に失敗として batch_job_logs へ残す。
        int total = 0;
        RuntimeException failure = null;
        try {
            total += reconcileOrphanConsumptions();
        } catch (RuntimeException e) {
            failure = e;
            log.error("シフト予算消化 整合バッチ: 孤児消化の整合が失敗（次回実行で再試行）", e);
        }
        try {
            total += reconcileUnassignedPlannedConsumptions();
        } catch (RuntimeException e) {
            failure = failure != null ? failure : e;
            log.error("シフト予算消化 整合バッチ: 割当解除の取りこぼし（予算消化）の整合が失敗（次回実行で再試行）", e);
        }
        try {
            total += reconcileUnassignedShiftSlotTodos();
        } catch (RuntimeException e) {
            failure = failure != null ? failure : e;
            log.error("シフト予算消化 整合バッチ: 割当解除の取りこぼし（ToDo）の整合が失敗（次回実行で再試行）", e);
        }
        try {
            // 取消ではなく作成（作り漏れ）なので、取消件数の合計には足さない
            reconcileMissingShiftSlotTodos();
        } catch (RuntimeException e) {
            failure = failure != null ? failure : e;
            log.error("シフト予算消化 整合バッチ: 作り漏れ（ToDo）の整合が失敗（次回実行で再試行）", e);
        }
        try {
            // 取消ではなく再開（アーカイブ解除の取りこぼし。CMP-261203-1211 PR-2）なので、取消件数の合計には足さない
            reconcileShiftTodosOfUnarchivedSchedules();
        } catch (RuntimeException e) {
            failure = failure != null ? failure : e;
            log.error("シフト予算消化 整合バッチ: アーカイブ解除の取りこぼし（ToDo 再開）の整合が失敗（次回実行で再試行）", e);
        }
        try {
            // 取消ではなく開き直し（戻された人の ToDo）なので、取消件数の合計には足さない
            reconcileReassignedShiftSlotTodos();
        } catch (RuntimeException e) {
            failure = failure != null ? failure : e;
            log.error("シフト予算消化 整合バッチ: 割当に戻された人の ToDo の開き直しが失敗（次回実行で再試行）", e);
        }
        log.info("シフト予算消化 整合バッチ: 全体の取消件数={}", total);
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * 孤児 PLANNED 消化を取り消す本体。
     *
     * <p>{@link BatchEndpoint} 付与メソッドは戻り値を運用画面へ返せないため、件数を返す本体を
     * 分離してテストと運用ログの双方から実数を確認できるようにしている。</p>
     *
     * @return 取り消した消化レコードの件数（0 なら整合済み）
     */
    public int reconcileOrphanConsumptions() {
        List<ShiftBudgetConsumptionRepository.OrphanConsumptionShiftRow> orphans =
                consumptionRepository.findShiftsWithOrphanPlannedConsumptions(BATCH_SIZE);
        if (orphans.isEmpty()) {
            log.info("シフト予算消化 整合バッチ: 孤児 PLANNED 消化なし（整合 OK）");
            return 0;
        }

        log.warn("シフト予算消化 整合バッチ: 孤児 PLANNED 消化を検出。対象シフト数={}", orphans.size());
        int cancelledTotal = 0;
        int failedShifts = 0;

        for (ShiftBudgetConsumptionRepository.OrphanConsumptionShiftRow orphan : orphans) {
            Long shiftId = orphan.getShiftId();
            Long teamId = orphan.getTeamId();
            try {
                // F01.2.1 AC-G125: 監査ログの組織は、チームの親組織を再解決せず、実際に取り消した消化行が紐づく
                // 割当の組織（計上時の組織）を使い、組織ごとに実際の取消件数を出す。取消前の PLANNED 全件で数えると、
                // 公開中シフトの整合取消（削除済み枠の行だけ取り消し、有効枠の行は残す）で件数・組織を過大に記録する。
                // 候補選択時の公開世代を上限に固定する。待機中に再公開された新世代は取り消さない（CMP-261021-0718）。
                ShiftBudgetConsumptionService.CancelOutcome outcome = consumptionService.cancelOrphansForShift(shiftId, orphan.getPublicationGeneration());
                int cancelled = outcome.cancelled();
                Map<Long, Long> plannedByOrg = outcome.cancelledByOrganization();
                if (cancelled == 0) {
                    // 直前に別経路（リスナー・並行実行）が取り消し済み。競合であって異常ではない。
                    log.info("シフト予算消化 整合バッチ: 取消対象なし（他経路が先に収束済み）: shiftId={}", shiftId);
                    continue;
                }
                cancelledTotal += cancelled;
                for (Map.Entry<Long, Long> entry : plannedByOrg.entrySet()) {
                    auditLogService.record(
                            "SHIFT_BUDGET_CONSUMPTION_CANCELLED",
                            null, null,
                            teamId, entry.getKey(),
                            null, null, null,
                            String.format("{\"shift_schedule_id\":%d,\"cancelled_count\":%d,\"source\":\"RECONCILE_BATCH\"%s}",
                                    shiftId, entry.getValue(), ShiftBudgetCancellationAuditService.cancelReasonsMember(
                                            outcome.cancelReasonsByOrganization().get(entry.getKey()))));
                }
                log.warn("シフト予算消化 整合バッチ: 孤児消化を取消: shiftId={}, teamId={}, 件数={}",
                        shiftId, teamId, cancelled);
            } catch (Exception e) {
                // 1 シフトの失敗で他シフトの修復を止めない（cancelAllForShift は REQUIRES_NEW）。
                // 握りつぶしではなく、次回実行が同じ孤児条件で必ず拾い直す設計である。
                failedShifts++;
                log.error("シフト予算消化 整合バッチ: 取消失敗（次回実行で再試行）: shiftId={}", shiftId, e);
            }
        }

        log.warn("シフト予算消化 整合バッチ完了: 対象シフト={}, 取消消化={}, 失敗シフト={}",
                orphans.size(), cancelledTotal, failedShifts);
        return cancelledTotal;
    }

    /**
     * 割当 JSON にいない人に残った PLANNED 消化を取り消す（取りこぼしの最終的な受け皿。CMP-261125-2115）。
     *
     * <p>1 組の失敗は他の組を止めない（取消は (slot, user) ごとに {@code REQUIRES_NEW}）。失敗した組は検出条件に
     * 残るので、次回の実行が同じ条件で拾い直す。</p>
     *
     * @return 取り消した消化レコードの件数
     */
    public int reconcileUnassignedPlannedConsumptions() {
        List<ShiftBudgetConsumptionRepository.UnassignedPlannedRow> rows =
                consumptionRepository.findUnassignedPlannedConsumptions(UNASSIGNED_BATCH_SIZE);
        if (rows.isEmpty()) {
            log.info("シフト予算消化 整合バッチ: 割当を外された人の PLANNED 消化なし（整合 OK）");
            return 0;
        }
        log.warn("シフト予算消化 整合バッチ: 割当を外された人の PLANNED 消化を検出。組数={}", rows.size());
        // 枠ごとにまとめ、監査ログを（枠, 組織）ごとに 1 件にする。
        Map<Long, List<ShiftBudgetConsumptionRepository.UnassignedPlannedRow>> bySlot = new LinkedHashMap<>();
        rows.forEach(r -> bySlot.computeIfAbsent(r.getSlotId(), k -> new ArrayList<>()).add(r));
        int cancelled = 0;
        int failed = 0;
        for (Map.Entry<Long, List<ShiftBudgetConsumptionRepository.UnassignedPlannedRow>> entry : bySlot.entrySet()) {
            var first = entry.getValue().get(0);
            try {
                var result = assignmentRemovalService.reconcileUnassignedUsers(first.getTeamId(),
                        entry.getKey(), entry.getValue().stream().map(r -> r.getUserId()).toList());
                cancelled += result.cancelledCount();
                failed += result.failedUserIds().size();
            } catch (Exception e) {
                failed += entry.getValue().size();
                log.error("シフト予算消化 整合バッチ: 割当解除の取りこぼしの取消に失敗（次回実行で再試行）: slotId={}",
                        entry.getKey(), e);
            }
        }
        log.warn("シフト予算消化 整合バッチ: 割当を外された人の PLANNED 消化の整合完了: 検出={}, 取消={}, 失敗={}",
                rows.size(), cancelled, failed);
        return cancelled;
    }

    /**
     * 担当していない人の、枠に紐づいた未完了の個人 ToDo を取り消す（取りこぼしの最終的な受け皿。CMP-261125-2115）。
     *
     * @return CANCELLED にした ToDo の件数
     */
    public int reconcileUnassignedShiftSlotTodos() {
        int cancelled = shiftSlotTodoCancelService.cancelTodosOfUnassignedUsers(UNASSIGNED_BATCH_SIZE);
        if (cancelled > 0) {
            log.warn("シフト予算消化 整合バッチ: 割当を外された人の個人 ToDo を取消: 件数={}", cancelled);
        }
        return cancelled;
    }

    /**
     * アーカイブ解除で OPEN に戻すはずの ToDo が、戻されないまま残っているシフト表を拾い直す
     * （取りこぼしの最終的な受け皿。CMP-261203-1211 PR-2）。
     *
     * <p>解除の再開（{@code ShiftUnarchivedToTodoReopenListener}）は {@code @Async("event-pool")} + {@code AFTER_COMMIT} で、
     * 例外はログに残るだけ・プールが溢れればイベントが捨てられる。いまも PUBLISHED なのに、アーカイブで取り消された
     * （理由 SHIFT_ARCHIVED）・いまも担当・未削除の枠の個人 ToDo が残っていれば、解除の再開を取りこぼした状態なので、
     * 実行時と同じ述語・同じ Service で戻す。1 シフト表ずつ別 TX（1 件の失敗が他を止めない。失敗は次回が拾い直す）。</p>
     *
     * <p>{@code FEATURE_SHIFT_ENABLED} が無効ならスキップする（再開側のリスナー・作り漏れの作成と止まり方を揃える）。</p>
     *
     * @return 再開した ToDo の件数
     */
    public int reconcileShiftTodosOfUnarchivedSchedules() {
        if (!featureFlagService.isEnabled(SHIFT_FEATURE_KEY)) {
            log.debug("シフト予算消化 整合バッチ: {} が無効のためアーカイブ解除の ToDo 再開をスキップ", SHIFT_FEATURE_KEY);
            return 0;
        }
        int reopened = 0;
        for (Long scheduleId : shiftScheduleTodoArchiveService.findPublishedSchedulesWithReopenableTodos(
                UNASSIGNED_BATCH_SIZE)) {
            try {
                reopened += shiftScheduleTodoArchiveService.reopenForUnarchivedSchedule(scheduleId);
            } catch (RuntimeException e) {
                log.error("シフト予算消化 整合バッチ: アーカイブ解除の ToDo 再開に失敗（次回実行で再試行）: scheduleId={}",
                        scheduleId, e);
            }
        }
        if (reopened > 0) {
            log.warn("シフト予算消化 整合バッチ: アーカイブ解除で戻し損ねた ToDo を再開: 件数={}", reopened);
        }
        return reopened;
    }

    /**
     * 公開済みなのに、担当者の枠連動の個人 ToDo が無い組を作る（取りこぼしの最終的な受け皿。CMP-261202-1521）。
     *
     * <p>公開時の作成（{@code ShiftToTaskListener}）は {@code @Async("event-pool")} + {@code AFTER_COMMIT} で、
     * 1 組の失敗・イベントの脱落が起きうる。状態だけを見て作る。取消済み・論理削除済みの ToDo が在る組は作らない
     * （取消を OPEN に戻さない）。上の取消側の整合とは独立（片方が失敗してももう片方は走る）。</p>
     *
     * <p>バッチ全体は予算整合のため常時実行だが、ToDo の作成は {@code FEATURE_SHIFT_ENABLED} が無効ならスキップする
     * （公開時の {@code ShiftToTaskListener}・取消側・自動アーカイブと止まり方を揃える）。</p>
     *
     * @return 作成した ToDo の件数
     */
    public int reconcileMissingShiftSlotTodos() {
        if (!featureFlagService.isEnabled(SHIFT_FEATURE_KEY)) {
            log.debug("シフト予算消化 整合バッチ: {} が無効のため作り漏れ ToDo の作成をスキップ", SHIFT_FEATURE_KEY);
            return 0;
        }
        var result = shiftSlotTodoCreateService.createMissingForPublishedSchedules(UNASSIGNED_BATCH_SIZE);
        if (result.created() > 0) {
            log.warn("シフト予算消化 整合バッチ: 作り漏れの個人 ToDo を作成: 件数={}", result.created());
        }
        return result.created();
    }

    /**
     * 割当に戻された人の、割当解除で取り消した ToDo を開き直す（取りこぼしの最終的な受け皿。CMP-261203-1214）。
     *
     * <p>「割当 JSON にいるのに、{@code SHIFT_UNASSIGNED} で取消済みの個人 ToDo」を状態だけを見て OPEN に戻す。
     * {@code ShiftAssignmentAddedListener} の失敗・{@code event-pool} の溢れによるイベントの脱落を拾う。取消側の整合
     * （{@link #reconcileUnassignedShiftSlotTodos}）とは逆向き（片方が失敗してももう片方は走る）。本人が取り消したもの・
     * アーカイブで取り消したもの・終わった枠は開き直さない。</p>
     *
     * <p>ToDo の作成側と同じく {@code FEATURE_SHIFT_ENABLED} が無効ならスキップする。</p>
     *
     * @return 開き直した ToDo の件数
     */
    public int reconcileReassignedShiftSlotTodos() {
        if (!featureFlagService.isEnabled(SHIFT_FEATURE_KEY)) {
            log.debug("シフト予算消化 整合バッチ: {} が無効のため開き直しをスキップ", SHIFT_FEATURE_KEY);
            return 0;
        }
        return shiftSlotTodoCreateService.reopenReassignedCancelledTodos(UNASSIGNED_BATCH_SIZE);
    }
}
