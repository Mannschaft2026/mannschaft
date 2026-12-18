package com.mannschaft.app.shiftbudget.closecorrection;

import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.batch.ShiftBudgetRetryBatchJob;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetFailedEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetFailedEventRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetRetryExecutor;
import com.mannschaft.app.shiftbudget.service.ThresholdAlertEvaluationService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-260909-2152 検分指摘4: 閾値の判定は、訂正の入口に限らず全入口（消化記録・取消の公開リスナー、失敗イベントの再試行）で
 * 訂正後の消化額を使う。これらの入口が呼ぶ {@code evaluateAndTrigger} が、未訂正のキャッシュだけで判定してはならない。
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-260909-2152 閾値判定の全入口は訂正後の消化額を使う（実DB）")
class MonthlyCloseCorrectionThresholdEntryIT extends MonthlyCloseCorrectionTestBase {

    @Autowired private ThresholdAlertEvaluationService thresholdAlertEvaluationService;
    @Autowired private ShiftBudgetFailedEventRepository failedEventRepository;
    @Autowired private ShiftBudgetRetryExecutor retryExecutor;

    @Test
    @DisplayName("試練46 減額訂正で訂正後58%の割当は、公開リスナー・再試行の入口（evaluateAndTrigger）でも警告を発火しない")
    void 試練46_公開入口も訂正後消化額で判定する() throws Exception {
        Long allocationId = allocation("10000");
        planned(allocationId, workerId, "1200", "4");
        planned(allocationId, workerId, "1300", "4");
        closeJune();
        Long lineA = consumptionIdOf(allocationId, "1200");
        // 4800 → 600（0.5h×1200）で当月は 5800 円（58%）。キャッシュは訂正されず 10000 円（100%）のまま
        postCorrection(adminId, allocationId, modify(lineA, "0.5", "1200", 0, "退勤打刻の誤り"))
                .andExpect(MockMvcResultMatchers.status().isCreated());
        assertThat(alertCount(allocationId)).as("訂正の入口は訂正後の消化額で判定済み").isZero();

        thresholdAlertEvaluationService.evaluateAndTrigger(allocationId);

        assertThat(alertCount(allocationId)).as("未訂正のキャッシュ（100%）で警告を発火してはならない").isZero();
    }

    @Test
    @DisplayName("試練50 閾値判定も reader と同じ式（生存 CONFIRMED の生合計＋丸め前の訂正差額）。確定額の集計列が 0 にずれた割当を"
            + "4200円減額して一覧が 5800円（58%）なら、訂正直後の再判定・公開入口のどちらも警告を発火しない（CMP-261216-2330 と同根）")
    void 試練50_閾値判定は確定額の集計列を使わない() throws Exception {
        Long allocationId = allocation("10000");
        planned(allocationId, workerId, "1200", "4");
        planned(allocationId, workerId, "1300", "4");
        closeJune();
        // CMP-260910-1556 の部分適用で確定額の集計列だけが 0 のままずれた割当（消化額 10000・生存 CONFIRMED 10000）
        jdbc.update("UPDATE shift_budget_allocations SET confirmed_amount = 0 WHERE id = ?", allocationId);
        Long lineA = consumptionIdOf(allocationId, "1200");
        postCorrection(adminId, allocationId, modify(lineA, "0.5", "1200", 0, "退勤打刻の誤り"))
                .andExpect(MockMvcResultMatchers.status().isCreated());
        assertAllocationAmounts(adminId, allocationId, "5800", "5800", "-4200");
        assertThat(alertCount(allocationId)).as("訂正直後の再判定は一覧と同じ 5800円（58%）で判定する").isZero();

        thresholdAlertEvaluationService.evaluateAndTrigger(allocationId);

        assertThat(alertCount(allocationId)).as("公開入口も一覧と同じ値で判定する").isZero();
    }

    @Test
    @DisplayName("試練60 Codex r3 P1-A 失敗イベントの手動再試行（THRESHOLD_ALERT・管理 API）も、訂正後の消化額（58%）で判定し、"
            + "未訂正のキャッシュ（100%）で警告を発火しない")
    void 試練60_閾値警告の手動再試行は訂正後消化額で判定する() throws Exception {
        Long allocationId = reducedTo58Percent();
        Long eventId = failedEvent(ShiftBudgetFailedEventType.THRESHOLD_ALERT, allocationId, "{}");

        mvc.perform(as(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .post("/api/v1/shift-budget/failed-events/{id}/retry", eventId), adminId, orgId))
                .andExpect(MockMvcResultMatchers.status().isOk())
                .andExpect(MockMvcResultMatchers.jsonPath("$.data.status").value("SUCCEEDED"));

        assertThat(alertCount(allocationId)).as("再試行でも未訂正のキャッシュ（100%）で警告を発火してはならない").isZero();
    }

    @Test
    @DisplayName("試練61 Codex r3 P1-A 失敗イベントのバッチ再試行（WORKFLOW_START）も、訂正後の消化額（58%）で判定し、"
            + "警告・ワークフローを起動しない")
    void 試練61_ワークフロー起動のバッチ再試行は訂正後消化額で判定する() throws Exception {
        Long allocationId = reducedTo58Percent();
        Long eventId = failedEvent(ShiftBudgetFailedEventType.WORKFLOW_START, allocationId,
                "{\"allocation_id\":" + allocationId + "}");

        new ShiftBudgetRetryBatchJob(failedEventRepository, retryExecutor).run();

        assertThat(jdbc.queryForObject("SELECT status FROM shift_budget_failed_events WHERE id = ?", String.class,
                eventId)).as("バッチが再試行した").isEqualTo("SUCCEEDED");
        assertThat(alertCount(allocationId)).as("再試行でも未訂正のキャッシュ（100%）で警告を発火してはならない").isZero();
    }

    /** 予算 10000円・当月 10000円（100%）を締め、4200円減額訂正して当月 5800円（58%）にした割当。キャッシュは 100% のまま。 */
    private Long reducedTo58Percent() throws Exception {
        Long allocationId = allocation("10000");
        planned(allocationId, workerId, "1200", "4");
        planned(allocationId, workerId, "1300", "4");
        closeJune();
        Long lineA = consumptionIdOf(allocationId, "1200");
        postCorrection(adminId, allocationId, modify(lineA, "0.5", "1200", 0, "退勤打刻の誤り"))
                .andExpect(MockMvcResultMatchers.status().isCreated());
        assertThat(alertCount(allocationId)).as("訂正の入口は訂正後の消化額で判定済み").isZero();
        return allocationId;
    }

    /** 再試行待ちの失敗イベント（最終試行から十分経過）。 */
    private Long failedEvent(ShiftBudgetFailedEventType type, Long allocationId, String payload) {
        Long id = failedEventRepository.saveAndFlush(ShiftBudgetFailedEventEntity.builder().organizationId(orgId)
                .eventType(type).sourceId(allocationId).payload(payload).errorMessage("初回の失敗")
                .retryCount(0).status(ShiftBudgetFailedEventStatus.PENDING).build()).getId();
        jdbc.update("UPDATE shift_budget_failed_events SET created_at = ?, updated_at = ? WHERE id = ?",
                java.time.LocalDateTime.of(2026, 1, 1, 0, 0), java.time.LocalDateTime.of(2026, 1, 1, 0, 0), id);
        return id;
    }

    private int alertCount(Long allocationId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM budget_threshold_alerts WHERE allocation_id = ?",
                Integer.class, allocationId);
        return n == null ? 0 : n;
    }
}
