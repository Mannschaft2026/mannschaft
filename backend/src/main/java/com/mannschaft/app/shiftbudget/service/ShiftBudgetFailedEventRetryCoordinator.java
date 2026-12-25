package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.FailedEventResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 失敗イベントの手動再試行（管理 API）の段取り役（CMP-260909-2152 確定設計 r3(2)）。<b>{@code @Transactional} を付けない</b>。
 *
 * <ol>
 *   <li>機能フラグ・認可（既存の手動 API の認可規則のまま。{@link ShiftBudgetFailedEventService#requireBudgetAdmin}）</li>
 *   <li>着手（claim）: 自 TX で RETRYING＋retry_count++ をコミット。他組織・不在は 404、対象外・終端・実行中リース内は 409</li>
 *   <li>TX の外で再実行（{@link ShiftBudgetRetryExecutor#run}）</li>
 *   <li>結果の記録: 自 TX の条件付き記録（{@code status='RETRYING' AND retry_count=試行番号}）。後から着手した実行や手動補正があれば捨てる</li>
 *   <li>監査ログ</li>
 * </ol>
 *
 * <p>バッチ（{@code ShiftBudgetRetryBatchJob}）も同じ着手・実行・記録（{@link ShiftBudgetRetryExecutor#execute}）を通る。
 * 実行中は失敗イベントの行ロックも TX も握らないため、手動の実行中にバッチが走っても待たずにその行を飛ばす。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftBudgetFailedEventRetryCoordinator {

    private final ShiftBudgetFeatureService featureService;
    private final ShiftBudgetFailedEventService failedEventService;
    private final ShiftBudgetRetryExecutor retryExecutor;
    private final AuditLogService auditLogService;

    /**
     * 個別再実行（管理 API、{@code BUDGET_ADMIN} 権限必須）。
     *
     * <p>対応3種はEXHAUSTEDでも運用判断による再試行を許容する。非対応種別・SUCCEEDED・MANUAL_RESOLVED・
     * 実行中（RETRYING でリース内）は、状態を変更せず {@code FAILED_EVENT_NOT_RETRIABLE} (409) を返す。</p>
     */
    public FailedEventResponse retry(Long organizationId, Long failedEventId) {
        featureService.requireEnabled(organizationId);
        failedEventService.requireBudgetAdmin(organizationId);
        Long currentUserId = SecurityUtils.getCurrentUserIdOrNull();

        ShiftBudgetRetryClaim claim = failedEventService.claimForManualRetry(organizationId, failedEventId);
        boolean success = retryExecutor.run(claim);
        FailedEventResponse result = failedEventService.get(organizationId, failedEventId);

        auditLogService.record(
                "FAILED_EVENT_RETRIED",
                currentUserId, null,
                null, organizationId,
                null, null, null,
                String.format("{\"failed_event_id\":%d,\"event_type\":\"%s\",\"success\":%s,"
                                + "\"retry_count\":%d,\"new_status\":\"%s\"}",
                        failedEventId, result.eventType(), success, result.retryCount(), result.status()));

        log.info("F08.7 失敗イベント手動再実行: id={}, attempt={}, success={}, newStatus={}",
                failedEventId, claim.attempt(), success, result.status());
        return result;
    }
}
