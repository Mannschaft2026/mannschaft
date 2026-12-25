package com.mannschaft.app.shiftbudget;

import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetRetryBatchJob;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetRetryExecutor;
import com.mannschaft.app.shiftbudget.service.ThresholdAlertEvaluationService;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-260909-2152 試練 22・30・31・38 — 閾値警告とワークフロー起動の再試行を実 DB で検査する。
 *
 * <p>確定設計:</p>
 * <ul>
 *   <li>r2「閾値 ThresholdAlertCoordinator」: 訂正後消化額で判定し、alert INSERT は shiftbudget TX、
 *       ワークフロー起動は TX 外、alert への書き戻しは別 TX の条件付き UPDATE。</li>
 *   <li>r2 reader: 「ワークフロー再試行は閾値を再判定せず保存済み alert_id に対して起動」。
 *       訂正なし割当の消化額は max(消化額, 確定額)。</li>
 *   <li>r3(3)(4): workflow 側 {@code startOrResumeForSource} が同 source の申請を 1 件に保ち、
 *       作成と提出を同 TX で行い、既存 DRAFT は提出を再開する。</li>
 *   <li>r4-4: AC9a 新規作成＋提出失敗→申請・ステップ 0 件→再試行で 1 件提出・書き戻し一致。
 *       AC9b 既存 DRAFT→再試行で同じ申請 ID を提出し新申請なし。</li>
 * </ul>
 *
 * <p>ワークフロー起動の失敗は、雛形の承認者 JSON を壊す（提出時の承認者解析で必ず落ちる）という
 * <b>データ由来の実失敗</b>で作る。モックで例外を差し込まないため、実装がどの内部メソッドを
 * 経由しても同じ条件で落ちる。</p>
 */
@DisplayName("CMP-260909-2152 試練22・30・31・38 閾値警告とワークフロー起動の再試行（実DB）")
class ShiftBudgetWorkflowRetryIT extends ShiftBudgetCmp2152RealDbTestBase {

    @Autowired private ShiftBudgetRetryExecutor retryExecutor;
    @Autowired private WorkflowRequestRepository workflowRequestRepository;

    // ═══════════════════════════ 試練38（AC9a / AC9b） ═══════════════════════════

    @Test
    @DisplayName("試練38 AC9a 作成は通るが提出で落ちる→申請もステップも 0 件、着手/結果記録は残る→原因除去後の再試行で 1 件提出し alert へ書き戻す")
    void AC9a_提出失敗は申請を残さず再試行で1件提出する() throws Exception {
        Long templateId = seedWorkflowTemplate(true);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        seedAlert(allocationId, 80, "10000");
        Long alertId = seedAlert(allocationId, 100, "10000");
        Long eventId = seedWorkflowStartEvent(allocationId, alertId, templateId);

        int first = manualRetry(eventId);

        assertThat(first).isEqualTo(200);
        assertThat(workflowRequestCountForTemplate(templateId))
                .as("作成と提出は同じ TX。提出で落ちたら下書きの申請を残してはならない")
                .isZero();
        assertThat(workflowStepCountForTemplate(templateId)).isZero();
        assertThat(alertWorkflowRequestId(alertId)).isNull();
        assertThat(failedEventStatus(eventId))
                .as("実行中の失敗でも結果記録（PENDING へ戻す）がコミットされ、次回の再試行対象に残る")
                .isEqualTo("PENDING");
        assertThat(failedEventRetryCount(eventId)).as("着手記録（retry_count++）が巻き戻っていない").isEqualTo(1);
        assertThat(failedEventRow(eventId).get("last_retried_at")).isNotNull();
        // 出陣時の訂正: error_message は初回の診断を保持する（F08.7 §6.8・CMP-260910-1606 の保存契約）。
        // 今回の失敗理由はログに残る。試練の「今回の理由で上書き」は既存契約と矛盾するため期待を改めた。
        assertThat((String) failedEventRow(eventId).get("error_message"))
                .as("初回の診断情報を保持する（再試行の失敗で上書きしない）")
                .isEqualTo("CMP-260909-2152 試練: 初回失敗");

        repairWorkflowTemplate(templateId);
        int second = manualRetry(eventId);

        List<Long> requests = liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId);
        assertThat(second).isEqualTo(200);
        assertThat(requests).as("保存済み alert に対して申請がちょうど 1 件").hasSize(1);
        assertThat(workflowRequestStatus(requests.get(0))).isEqualTo("IN_PROGRESS");
        assertThat(workflowRequestStepCount(requests.get(0))).isEqualTo(1);
        assertThat(alertWorkflowRequestId(alertId)).as("alert の書き戻し先が提出した申請と一致").isEqualTo(requests.get(0));
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
        assertThat(failedEventRetryCount(eventId)).isEqualTo(2);
    }

    @Test
    @DisplayName("試練38 AC9b 同じ alert の DRAFT 申請が残っていれば、再試行はその申請 ID を提出し新しい申請を作らない")
    void AC9b_既存DRAFTを再開する() throws Exception {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        seedAlert(allocationId, 80, "10000");
        Long alertId = seedAlert(allocationId, 100, "10000");
        Long draftId = workflowRequestRepository.save(WorkflowRequestEntity.builder()
                .templateId(templateId)
                .scopeType("ORGANIZATION")
                .scopeId(orgId)
                .title("CMP2152 作成済み・未提出")
                .sourceType(ALERT_SOURCE_TYPE)
                .sourceId(alertId)
                .build()).getId();
        Long eventId = seedWorkflowStartEvent(allocationId, alertId, templateId);

        int status = manualRetry(eventId);

        assertThat(status).isEqualTo(200);
        assertThat(liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId))
                .as("新しい申請を作らず既存の下書き 1 件のまま")
                .containsExactly(draftId);
        assertThat(workflowRequestStatus(draftId)).as("下書きの提出が再開されている").isEqualTo("IN_PROGRESS");
        assertThat(workflowRequestStepCount(draftId)).isEqualTo(1);
        assertThat(alertWorkflowRequestId(alertId)).isEqualTo(draftId);
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
    }

    // ═══════════════════════════ 試練22 ═══════════════════════════

    @Test
    @DisplayName("試練22 alert 保存済み→起動失敗（バッチ）→減額で 100% 未満へ→再試行（バッチ）でも保存済み alert に 1 件起票し書き戻す")
    void 減額後のバッチ再試行でも保存済みalertに起票する() throws Exception {
        Long templateId = seedWorkflowTemplate(true);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        seedAlert(allocationId, 80, "10000");
        Long alertId = seedAlert(allocationId, 100, "10000");
        Long eventId = seedWorkflowStartEvent(allocationId, alertId, templateId);

        new ShiftBudgetRetryBatchJob(failedEventRepository, retryExecutor).run();

        assertThat(failedEventStatus(eventId))
                .as("バッチでも実行中の失敗は結果記録としてコミットされ PENDING で残る")
                .isEqualTo("PENDING");
        assertThat(failedEventRetryCount(eventId)).isEqualTo(1);
        assertThat(liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId)).isEmpty();

        // 締め後の減額訂正で消化が 100% を下回った状態（閾値を再判定すれば起票されない）
        jdbc.update("UPDATE shift_budget_allocations SET consumed_amount = 3000 WHERE id = ?", allocationId);
        repairWorkflowTemplate(templateId);
        expireLease(eventId);

        new ShiftBudgetRetryBatchJob(failedEventRepository, retryExecutor).run();

        List<Long> requests = liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId);
        assertThat(requests)
                .as("再試行は閾値を再判定せず、保存済み alert_id に対して起動する（減額で起票が消えない）")
                .hasSize(1);
        assertThat(workflowRequestStatus(requests.get(0))).isEqualTo("IN_PROGRESS");
        assertThat(alertWorkflowRequestId(alertId)).isEqualTo(requests.get(0));
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
        assertThat(failedEventRetryCount(eventId)).isEqualTo(2);
    }

    // ═══════════════════════════ 試練30 ═══════════════════════════

    @Test
    @DisplayName("試練30 THRESHOLD_ALERT の手動再試行は訂正後消化額（訂正なしは max(消化額, 確定額)）で判定し 100% 警告と起票を行う")
    void 手動再試行は訂正後消化額で判定する() throws Exception {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        // 消化額キャッシュ 9,000 円（90%）だが確定額 10,050 円 → 訂正後消化額 10,050 円（100.5%）
        Long allocationId = seedAllocation("10000", "9000", "10050");
        // 訂正後消化額の確定額部分は集計列ではなく生存 CONFIRMED 明細の生合計（F08.7 §6.8）なので、明細も置く
        seedConsumption(allocationId, 9030L, budgetAdminId, "1000", "10.05", ShiftBudgetConsumptionStatus.CONFIRMED);
        Long eventId = seedFailedEvent(ShiftBudgetFailedEventType.THRESHOLD_ALERT, allocationId,
                "{\"allocation_id\":" + allocationId + "}");

        int status = manualRetry(eventId);

        assertThat(status).isEqualTo(200);
        assertThat(alertThresholds(allocationId))
                .as("消化額キャッシュだけで判定すると 90% で 80% 警告しか出ない")
                .containsExactly(80, 100);
        Long alert100 = alertId(allocationId, 100);
        List<Long> requests = liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alert100);
        assertThat(requests).hasSize(1);
        assertThat(alertWorkflowRequestId(alert100)).isEqualTo(requests.get(0));
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("試練30 THRESHOLD_ALERT のバッチ再試行も訂正後消化額で判定する")
    void バッチ再試行は訂正後消化額で判定する() {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "9000", "10050");
        // 訂正後消化額の確定額部分は集計列ではなく生存 CONFIRMED 明細の生合計（F08.7 §6.8）なので、明細も置く
        seedConsumption(allocationId, 9030L, budgetAdminId, "1000", "10.05", ShiftBudgetConsumptionStatus.CONFIRMED);
        Long eventId = seedFailedEvent(ShiftBudgetFailedEventType.THRESHOLD_ALERT, allocationId,
                "{\"allocation_id\":" + allocationId + "}");

        new ShiftBudgetRetryBatchJob(failedEventRepository, retryExecutor).run();

        assertThat(alertThresholds(allocationId)).containsExactly(80, 100);
        Long alert100 = alertId(allocationId, 100);
        assertThat(liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alert100)).hasSize(1);
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
    }

    // ═══════════════════════════ 試練31 ═══════════════════════════

    @Test
    @DisplayName("試練31 同じ alert の WORKFLOW_START を手動 2 本が同時に再試行しても、申請は 1 件で書き戻し先が一致する")
    void 手動2本の同時再試行でも申請は1件() throws Exception {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        seedAlert(allocationId, 80, "10000");
        Long alertId = seedAlert(allocationId, 100, "10000");
        Long eventId = seedWorkflowStartEvent(allocationId, alertId, templateId);

        List<Integer> statuses = runConcurrently(() -> manualRetry(eventId), () -> manualRetry(eventId));

        assertThat(statuses).as("同時着手の一方は 409（実行中）で、500 等は出ない").allMatch(s -> s == 200 || s == 409);
        assertThat(statuses).contains(200);
        List<Long> requests = liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId);
        assertThat(requests).as("同じ alert に申請が 2 件立ってはならない").hasSize(1);
        assertThat(alertWorkflowRequestId(alertId)).isEqualTo(requests.get(0));
        assertThat(workflowRequestStepCount(requests.get(0))).isEqualTo(1);
    }

    @Test
    @DisplayName("試練31 同じ alert を指す 2 件の WORKFLOW_START をバッチと手動が同時に再試行しても、申請は 1 件で書き戻し先が一致する")
    void バッチと手動の同時再試行でも申請は1件() throws Exception {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        seedAlert(allocationId, 80, "10000");
        Long alertId = seedAlert(allocationId, 100, "10000");
        Long batchEvent = seedWorkflowStartEvent(allocationId, alertId, templateId);
        Long manualEvent = seedWorkflowStartEvent(allocationId, alertId, templateId);

        List<Integer> statuses = runConcurrently(
                () -> {
                    new ShiftBudgetRetryBatchJob(failedEventRepository, retryExecutor).run();
                    return 200;
                },
                () -> manualRetry(manualEvent));

        assertThat(statuses).allMatch(s -> s == 200 || s == 409);
        List<Long> requests = liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId);
        assertThat(requests).as("別々の失敗イベントでも同じ alert（source）への起票は 1 件に収束する").hasSize(1);
        assertThat(alertWorkflowRequestId(alertId)).isEqualTo(requests.get(0));
        assertThat(workflowRequestStatus(requests.get(0))).isEqualTo("IN_PROGRESS");
        assertThat(failedEventStatus(batchEvent)).isIn("SUCCEEDED", "PENDING", "RETRYING");
    }

    // ═══════════════════════════ #4559 検分1回目 ═══════════════════════════

    @Autowired private ThresholdAlertEvaluationService thresholdAlertEvaluationService;

    @Test
    @DisplayName("起動に失敗しても起票待ちは1行だけ残り（PENDING・未着手・診断あり）、バッチが1件起票する")
    void 起動失敗は起票待ち1行が残る() {
        Long templateId = seedWorkflowTemplate(true);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");

        thresholdAlertEvaluationService.evaluateAndTrigger(allocationId);

        Long alert100 = alertId(allocationId, 100);
        List<Map<String, Object>> rows = workflowStartRows();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("status")).isEqualTo("PENDING");
        assertThat(((Number) rows.get(0).get("retry_count")).intValue()).isZero();
        assertThat((String) rows.get(0).get("error_message")).isNotBlank();
        assertThat(((Number) rows.get(0).get("source_id")).longValue()).isEqualTo(alert100);

        repairWorkflowTemplate(templateId);
        new ShiftBudgetRetryBatchJob(failedEventRepository, retryExecutor).run();

        assertThat(liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alert100)).hasSize(1);
        assertThat(alertWorkflowRequestId(alert100)).isNotNull();
    }

    @Test
    @DisplayName("起動に成功した通常時は、管理一覧に起票待ちの行を残さない")
    void 成功時は行を残さない() {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");

        thresholdAlertEvaluationService.evaluateAndTrigger(allocationId);

        assertThat(alertWorkflowRequestId(alertId(allocationId, 100))).isNotNull();
        assertThat(workflowStartRows()).isEmpty();
    }

    @Test
    @DisplayName("別組織の申請が同じ警告を連携元にしていても、自組織の申請を起票して警告へ結び付ける")
    void 別組織の申請があっても起票する() throws Exception {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        Long alertId = seedAlert(allocationId, 100, "10000");
        Long foreign = workflowRequestRepository.save(WorkflowRequestEntity.builder()
                .templateId(templateId).scopeType("ORGANIZATION").scopeId(orgId + 1_000_000L).title("別組織")
                .sourceType(ALERT_SOURCE_TYPE).sourceId(alertId).build()).getId();
        Long eventId = seedWorkflowStartEvent(allocationId, alertId, templateId);

        assertThat(manualRetry(eventId)).isEqualTo(200);

        assertThat(alertWorkflowRequestId(alertId)).isNotNull().isNotEqualTo(foreign);
        assertThat(workflowRequestStatus(foreign)).isEqualTo("DRAFT");
    }

    @Test
    @DisplayName("payload の警告が不在（旧実装の巻き戻り）なら閾値を判定し直し、警告と起票を作る")
    void 警告不在は判定し直す() throws Exception {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        Long missingAlertId = nextId();
        Long eventId = seedWorkflowStartEvent(allocationId, missingAlertId, templateId);

        assertThat(manualRetry(eventId)).isEqualTo(200);

        assertThat(alertThresholds(allocationId)).containsExactly(80, 100);
        assertThat(liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId(allocationId, 100))).hasSize(1);
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("警告に結び付いた申請が論理削除されていれば、作り直さない")
    void 削除された申請は作り直さない() throws Exception {
        Long templateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(templateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        Long alertId = seedAlert(allocationId, 100, "10000");
        Long requestId = linkRequest(templateId, alertId);
        jdbc.update("UPDATE workflow_requests SET deleted_at = ? WHERE id = ?",
                java.time.LocalDateTime.of(2026, 6, 2, 0, 0), requestId);
        Long eventId = seedWorkflowStartEvent(allocationId, alertId, templateId);

        assertThat(manualRetry(eventId)).isEqualTo(200);

        assertThat(liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId)).isEmpty();
        assertThat(workflowRequestCountForTemplate(templateId)).isEqualTo(1);
        assertThat(alertWorkflowRequestId(alertId)).isEqualTo(requestId);
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("警告に結び付いた申請が下書きのまま生きていれば、雛形の設定が変わっていてもその申請の提出を再開する")
    void 結び付いた下書きは提出を再開する() throws Exception {
        Long templateId = seedWorkflowTemplate(false);
        Long newTemplateId = seedWorkflowTemplate(false);
        configureOverLimitWorkflow(newTemplateId);
        Long allocationId = seedAllocation("10000", "10000", "0");
        Long alertId = seedAlert(allocationId, 100, "10000");
        Long requestId = linkRequest(templateId, alertId);
        Long eventId = seedWorkflowStartEvent(allocationId, alertId, newTemplateId);

        assertThat(manualRetry(eventId)).isEqualTo(200);

        assertThat(liveWorkflowRequestIds(ALERT_SOURCE_TYPE, alertId)).containsExactly(requestId);
        assertThat(workflowRequestStatus(requestId)).isEqualTo("IN_PROGRESS");
        assertThat(failedEventStatus(eventId)).isEqualTo("SUCCEEDED");
    }

    // ───────────── ヘルパー ─────────────

    private Long linkRequest(Long templateId, Long alertId) {
        Long requestId = workflowRequestRepository.save(WorkflowRequestEntity.builder()
                .templateId(templateId).scopeType("ORGANIZATION").scopeId(orgId).title("結び付き済み")
                .sourceType(ALERT_SOURCE_TYPE).sourceId(alertId).build()).getId();
        jdbc.update("UPDATE budget_threshold_alerts SET workflow_request_id = ? WHERE id = ?", requestId, alertId);
        return requestId;
    }

    private List<Map<String, Object>> workflowStartRows() {
        return jdbc.queryForList("SELECT status, retry_count, error_message, source_id FROM shift_budget_failed_events "
                + "WHERE organization_id = ? AND event_type = 'WORKFLOW_START'", orgId);
    }

    private Long seedWorkflowStartEvent(Long allocationId, Long alertId, Long templateId) {
        return seedFailedEvent(ShiftBudgetFailedEventType.WORKFLOW_START, alertId,
                "{\"allocation_id\":" + allocationId + ",\"alert_id\":" + alertId
                        + ",\"workflow_id\":" + templateId + "}");
    }

    @FunctionalInterface
    private interface StatusCall {
        int call() throws Exception;
    }

    /** 2 つの呼び出しを CyclicBarrier で同時に走らせ、HTTP ステータス（例外は -1）を返す。 */
    private List<Integer> runConcurrently(StatusCall left, StatusCall right) throws InterruptedException {
        CyclicBarrier start = new CyclicBarrier(2);
        List<Integer> statuses = new CopyOnWriteArrayList<>();
        Thread a = new Thread(() -> statuses.add(callAfter(start, left)), "cmp2152-wf-A");
        Thread b = new Thread(() -> statuses.add(callAfter(start, right)), "cmp2152-wf-B");
        a.start();
        b.start();
        a.join(120_000);
        b.join(120_000);
        return statuses;
    }

    private static int callAfter(CyclicBarrier start, StatusCall call) {
        try {
            start.await(30, TimeUnit.SECONDS);
            return call.call();
        } catch (Exception e) {
            return -1;
        }
    }
}
