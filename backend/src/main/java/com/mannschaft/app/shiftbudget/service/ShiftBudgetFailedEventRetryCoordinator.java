package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.FailedEventResponse;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetFailedEventEntity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 失敗イベントの手動再試行（管理 API、{@code BUDGET_ADMIN}）の段取り役。<b>{@code @Transactional} を付けない</b>。
 *
 * <ol>
 *   <li>機能フラグ・認可・対象の検査（{@link ShiftBudgetFailedEventService#requireRetryTarget}。他組織・不在は 404、
 *       非対応種別・終端は 409。状態は変えない）</li>
 *   <li>再実行（{@link ShiftBudgetRetryExecutor#execute}。閾値の再判定に使う訂正差額を TX の外で読み、独立 TX で実行）</li>
 *   <li>結果の読み直し（{@link ShiftBudgetFailedEventService#get}）と監査ログ</li>
 * </ol>
 *
 * <p>CMP-260909-2152（Codex r3 P1-A）: 是正前は {@code ShiftBudgetFailedEventService#retry}（クラス単位の
 * {@code @Transactional}）が再実行を呼んでいたため、訂正差額（budget の値）を TX の外で読む場所が無く、再試行だけが
 * 未訂正のキャッシュで閾値を判定していた。段取りを TX の外へ出し、再試行もほかの入口と同じ訂正後の消化額で判定する。</p>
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
     * 個別再実行。対応3種は EXHAUSTED でも運用判断による再試行を許容する。
     * 非対応種別・SUCCEEDED・MANUAL_RESOLVED は、状態を変更せず {@code FAILED_EVENT_NOT_RETRIABLE} (409)。
     */
    public FailedEventResponse retry(Long organizationId, Long failedEventId) {
        featureService.requireEnabled(organizationId);
        failedEventService.requireBudgetAdmin(organizationId);
        ShiftBudgetFailedEventEntity target = failedEventService.requireRetryTarget(organizationId, failedEventId);
        Long currentUserId = SecurityUtils.getCurrentUserIdOrNull();
        boolean success = retryExecutor.execute(target);
        FailedEventResponse result = failedEventService.get(organizationId, failedEventId);

        auditLogService.record(
                "FAILED_EVENT_RETRIED",
                currentUserId, null,
                null, organizationId,
                null, null, null,
                String.format("{\"failed_event_id\":%d,\"event_type\":\"%s\",\"success\":%s,"
                                + "\"retry_count\":%d,\"new_status\":\"%s\"}",
                        failedEventId, result.eventType(), success, result.retryCount(), result.status()));

        log.info("F08.7 失敗イベント手動再実行: id={}, success={}, newStatus={}",
                failedEventId, success, result.status());
        return result;
    }
}
