package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.shiftbudget.ShiftBudgetCancelReason;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.stream.Collectors;

/**
 * 消化の取消の監査と閾値の再判定（取消リスナーと遅延回収の共通処理。CMP-260909-2152 r13 P2）。
 *
 * <p>監査・再判定は取消前の集計ではなく、実際に取り消した行（{@link ShiftBudgetConsumptionService.CancelOutcome} の組織別件数・
 * 割当）で行う（F01.2.1 AC-G125）。組織ごとに {@code SHIFT_BUDGET_CONSUMPTION_CANCELLED} を1件残し、影響した割当の閾値を再判定する。
 * 公開取消が締めの PREPARED 中に遅延し、回収で初めて取り消された場合も、回収側がこの処理を通す（最初の取消リスナーは取消0件で
 * 監査を残さないため）。</p>
 *
 * <p>TX を持たない（取消は呼出側の REQUIRES_NEW でコミット済み）。監査の投入失敗は組織ごとに隔離して ERROR ログを残し、
 * 他の組織の監査と閾値の再判定を続ける（r14）。閾値の再判定の失敗も続行し、その割当の組織で失敗イベント {@code THRESHOLD_ALERT} を残す。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftBudgetCancellationAuditService {

    /** 遅延回収で成立した取消の監査に付ける source。 */
    public static final String SOURCE_DEFERRAL_REPLAY = "DEFERRAL_REPLAY";

    private final AuditLogService auditLogService;
    private final ThresholdAlertEvaluationService thresholdAlertEvaluationService;
    private final ShiftBudgetFailedEventService failedEventService;

    /**
     * 監査 detail の末尾に足す取消理由の内訳（{@code ,"cancel_reasons":{"SHIFT_ARCHIVED":3}}。キーは enum の定義順）。
     * 通常取消・遅延回収・孤児整合の監査で共通（CMP-261021-0654）。内訳が無ければ（区別の導入前に保存した公開清掃の
     * 確定結果）空文字。
     */
    public static String cancelReasonsMember(Map<ShiftBudgetCancelReason, Long> reasons) {
        if (reasons == null || reasons.isEmpty()) {
            return "";
        }
        return reasons.entrySet().stream()
                .map(e -> "\"" + e.getKey().name() + "\":" + e.getValue())
                .collect(Collectors.joining(",", ",\"cancel_reasons\":{", "}"));
    }

    /**
     * 実際に取り消した分を監査し、影響した割当の閾値を再判定する。取消0件なら何もしない。
     *
     * @param scheduleId  シフトスケジュール ID
     * @param teamId      シフトのチーム（不明なら null）
     * @param actorUserId 操作者（自動処理は null）
     * @param outcome     取消の結果
     * @param source      取消の経路（通常の取消は null。遅延回収は {@link #SOURCE_DEFERRAL_REPLAY}）
     */
    public void recordCancelled(Long scheduleId, Long teamId, Long actorUserId,
                                ShiftBudgetConsumptionService.CancelOutcome outcome, String source) {
        if (outcome.cancelled() <= 0) {
            return;
        }
        for (Map.Entry<Long, Long> entry : outcome.cancelledByOrganization().entrySet()) {
            String reasons = cancelReasonsMember(outcome.cancelReasonsByOrganization().get(entry.getKey()));
            String detail = source == null
                    ? String.format("{\"shift_schedule_id\":%d,\"cancelled_count\":%d%s}",
                            scheduleId, entry.getValue(), reasons)
                    : String.format("{\"shift_schedule_id\":%d,\"cancelled_count\":%d,\"source\":\"%s\"%s}",
                            scheduleId, entry.getValue(), source, reasons);
            // 投入の失敗は組織ごとに隔離し、他の組織の監査と閾値の再判定は必ず続ける（取消は確定済みで、飛ばした処理は
            // 再実行されないため。再公開の掃除と同じ扱い。CMP-260909-2152 r14 P2）
            try {
                auditLogService.record("SHIFT_BUDGET_CONSUMPTION_CANCELLED", actorUserId, null, teamId, entry.getKey(),
                        null, null, null, detail);
            } catch (Exception auditEx) {
                log.error("F08.7 取消: 監査投入失敗（他組織の監査・閾値再判定は継続）: scheduleId={}, organizationId={}, count={}",
                        scheduleId, entry.getKey(), entry.getValue(), auditEx);
            }
        }
        // Phase 9-δ: CANCEL 後に影響 allocation の閾値判定を再評価する。失敗は続行し失敗イベントとして残す
        for (Map.Entry<Long, Long> entry : outcome.cancelledAllocationOrganizations().entrySet()) {
            Long allocationId = entry.getKey();
            try {
                thresholdAlertEvaluationService.evaluateAndTrigger(allocationId);
            } catch (Exception thresholdEx) {
                log.error("F08.7 取消: 閾値判定失敗（処理継続）: allocId={}, scheduleId={}", allocationId, scheduleId,
                        thresholdEx);
                try {
                    failedEventService.recordFailure(entry.getValue(), ShiftBudgetFailedEventType.THRESHOLD_ALERT,
                            allocationId,
                            Map.of("allocation_id", allocationId, "shift_schedule_id", scheduleId,
                                    "operation", "CANCEL_RE_EVALUATE"),
                            thresholdEx.getClass().getSimpleName() + ": " + thresholdEx.getMessage());
                } catch (Exception recEx) {
                    log.error("F08.7 取消: failed_events 記録自体も失敗（諦め）: orgId={}, allocId={}", entry.getValue(),
                            allocationId, recEx);
                }
            }
        }
    }
}
