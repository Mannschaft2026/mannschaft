package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetThresholdAlertMessages;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetFailedEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetFailedEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * F08.7 Phase 10-β: 失敗イベントの再実行アダプタ。
 *
 * <p>{@link ShiftBudgetFailedEventEntity#getEventType()} ごとに、
 * 対応する Service / Helper を呼び出して元処理を再試行する。</p>
 *
 * <p>CMP-260909-2152 β2: 再実行の本体は<b>トランザクションの外</b>で動かす（{@link #execute}・{@link #run} に
 * {@code @Transactional} を付けない）。着手（{@link ShiftBudgetFailedEventService#claim} 系）と結果記録
 * （{@link ShiftBudgetFailedEventService#recordResult}）はそれぞれ独立した短い TX でコミットされるため、
 * 実行中の失敗（ワークフロー提出の失敗など）でも着手記録と結果記録は残り、実行中に失敗イベントの行ロックも握らない。
 * 再実行の各処理（閾値判定・ワークフロー起動・通知再送）は、それぞれ自分のドメインの TX を自分で開く。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ShiftBudgetRetryExecutor {

    /** リトライ上限。{@link ShiftBudgetFailedEventEntity#markFailed} と整合させる。 */
    public static final int MAX_RETRY = 3;

    private final ShiftBudgetFailedEventRepository repository;
    private final ThresholdAlertEvaluationService thresholdAlertEvaluationService;
    private final ShiftBudgetNotificationResendService notificationResendService;
    private final ObjectMapper objectMapper;
    private final ShiftBudgetFailedEventService failedEventService;

    /**
     * 呼び出し元（バッチ）が選んだ世代の失敗イベントを再実行する。
     *
     * <p>取得時の世代（状態・試行回数・最終着手時刻）のままの場合に限り着手し（{@link ShiftBudgetFailedEventService#claimIfUnchanged}）、
     * 世代が進んでいれば {@code FAILED_EVENT_NOT_RETRIABLE} を投げて何もしない。</p>
     *
     * @return 成功 true / 失敗（再試行待ち or EXHAUSTED）・結果破棄 false
     */
    public boolean execute(ShiftBudgetFailedEventEntity snapshot) {
        ShiftBudgetRetryClaim claim = failedEventService.claimIfUnchanged(snapshot.getId(), snapshot.getStatus(),
                snapshot.getRetryCount(), snapshot.getLastRetriedAt());
        return run(claim);
    }

    /**
     * 着手済み（claim 済み）の失敗イベントを TX の外で再実行し、結果を条件付きで記録する。
     *
     * @return 実行が成功し、その結果が記録された場合 true
     */
    public boolean run(ShiftBudgetRetryClaim claim) {
        try {
            switch (claim.eventType()) {
                case THRESHOLD_ALERT -> retryThresholdAlert(claim);
                case WORKFLOW_START -> retryWorkflowStart(claim);
                case NOTIFICATION_SEND -> retryNotificationSend(claim);
                default -> throw new IllegalStateException("Unknown event type: " + claim.eventType());
            }
        } catch (Exception e) {
            log.error("F08.7 リトライ失敗: id={}, eventType={}, attempt={}",
                    claim.failedEventId(), claim.eventType(), claim.attempt(), e);
            String remaining = claim.eventType() == ShiftBudgetFailedEventType.NOTIFICATION_SEND
                    && e instanceof ShiftBudgetNotificationResendService.FailedRecipientsException partialFailure
                    ? payloadForFailedRecipients(claim, partialFailure) : null;
            failedEventService.recordResult(claim.failedEventId(), claim.attempt(), false, formatError(e), remaining);
            return false;
        }
        boolean recorded = failedEventService.recordResult(claim.failedEventId(), claim.attempt(), true, null, null);
        log.info("F08.7 リトライ成功: id={}, eventType={}, attempt={}, recorded={}",
                claim.failedEventId(), claim.eventType(), claim.attempt(), recorded);
        return recorded;
    }

    /**
     * 通知の部分失敗では、次回の再試行が未送信者だけに届くよう payload の {@code user_ids} を絞る。
     *
     * @return 差し替える payload。進捗を作れない場合は null（元 payload を保ち、失敗理由へ併記する）
     */
    private String payloadForFailedRecipients(ShiftBudgetRetryClaim claim,
                                              ShiftBudgetNotificationResendService.FailedRecipientsException failure) {
        try {
            Map<String, Object> payload = parsePayload(claim.payload());
            Object rawUserIds = payload.get("user_ids");
            if (!(rawUserIds instanceof List<?> currentUserIds) || currentUserIds.isEmpty()) {
                throw new IllegalStateException("NOTIFICATION_SEND payload has no valid user_ids list");
            }
            List<Long> currentIds = currentUserIds.stream()
                    .map(this::toLong)
                    .filter(Objects::nonNull)
                    .toList();
            if (currentIds.isEmpty() || currentIds.size() != currentUserIds.size()
                    || !currentIds.containsAll(failure.failedUserIds())) {
                throw new IllegalStateException("Failed recipient IDs are not present in payload user_ids");
            }
            payload.put("user_ids", failure.failedUserIds());
            return objectMapper.writeValueAsString(payload);
        } catch (Exception payloadFailure) {
            // 進捗を書けない場合は元payloadを保ち、次回に未送信者を失わないよう失敗理由へ併記する。
            failure.addSuppressed(payloadFailure);
            log.error("F08.7 通知再送の受信者進捗をpayloadへ保存できない: id={}", claim.failedEventId(), payloadFailure);
            return null;
        }
    }

    /** 上限到達・非対応の自動候補を、同じ世代の行が残っている場合に限り退避する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean retireBatchCandidate(ShiftBudgetFailedEventEntity snapshot) {
        ShiftBudgetFailedEventEntity entity = repository.findForUpdate(snapshot.getId(), snapshot.getOrganizationId())
                .orElse(null);
        if (entity == null || !sameGeneration(snapshot, entity)
                || (entity.getStatus() != ShiftBudgetFailedEventStatus.PENDING
                    && entity.getStatus() != ShiftBudgetFailedEventStatus.RETRYING)
                || !mustRetireFromBatch(entity)) {
            return false;
        }
        // 元処理が未実行の行は試行情報と初回診断を保持してキューから退避する。
        entity.markExhausted();
        repository.save(entity);
        return true;
    }

    public static boolean mustRetireFromBatch(ShiftBudgetFailedEventEntity entity) {
        return entity.getEventType() == null || !entity.getEventType().supportsRetry()
                || (entity.getRetryCount() != null && entity.getRetryCount() >= MAX_RETRY);
    }

    static boolean canRetryManually(ShiftBudgetFailedEventEntity entity) {
        return entity.getEventType() != null && entity.getEventType().supportsRetry()
                && entity.getStatus() != ShiftBudgetFailedEventStatus.SUCCEEDED
                && entity.getStatus() != ShiftBudgetFailedEventStatus.MANUAL_RESOLVED;
    }

    /** バッチが取得時に適用した状態・試行回数・待機間隔の条件も、同じ世代なら変わっていない。 */
    private static boolean sameGeneration(ShiftBudgetFailedEventEntity snapshot, ShiftBudgetFailedEventEntity entity) {
        return snapshot.getStatus() == entity.getStatus()
                && Objects.equals(snapshot.getRetryCount(), entity.getRetryCount())
                && Objects.equals(snapshot.getLastRetriedAt(), entity.getLastRetriedAt());
    }

    /**
     * {@code THRESHOLD_ALERT} の再実行: 訂正後の消化額（訂正なしは max(消化額, 確定額)）で閾値を判定し直す
     * （CMP-260909-2152。訂正差額の読取は TX の外、判定は独立 TX、ワークフロー起動は判定のコミット後）。
     */
    private void retryThresholdAlert(ShiftBudgetRetryClaim claim) {
        Long allocationId = claim.sourceId();
        if (allocationId == null) {
            throw new IllegalStateException("THRESHOLD_ALERT failed event has no source_id");
        }
        thresholdAlertEvaluationService.evaluateAndTrigger(allocationId);
    }

    /**
     * {@code WORKFLOW_START} の再実行（CMP-260909-2152 r2・r3(3)(4)）: 閾値を判定し直さず、<b>保存済みの警告（alert_id）</b>に対して
     * ワークフローを起動する。起票は {@code WorkflowRequestService#startOrResumeForSource} で連携元（警告）ごとに 1 件に保たれ、
     * 既存の下書きは提出を再開する。起動の失敗は例外のまま返し、この失敗イベントの結果として記録させる（新しい失敗イベントは作らない）。
     */
    private void retryWorkflowStart(ShiftBudgetRetryClaim claim) {
        Map<String, Object> payload = parsePayload(claim.payload());
        Long allocationId = toLong(payload.get("allocation_id"));
        if (allocationId == null) {
            throw new IllegalStateException("WORKFLOW_START payload has no allocation_id");
        }
        Long alertId = toLong(payload.get("alert_id"));
        if (alertId == null) {
            alertId = claim.sourceId();
        }
        thresholdAlertEvaluationService.startWorkflowForSavedAlert(allocationId, alertId, toLong(payload.get("workflow_id")));
    }

    /**
     * {@code NOTIFICATION_SEND} 失敗イベントの再実行（Issue #2990 L13 で是正）。
     *
     * <p>再送そのものは {@link ShiftBudgetNotificationResendService}（監査済み例外・
     * {@code NOT_SUPPORTED}）へ委譲する。是正前はここで
     * {@code notificationHelper.notifyAll(...)} を直接呼んでおり、その下流の
     * {@code createNotification}（{@code REQUIRED}）が再試行のトランザクションへ参加していたため、通知の DB 例外が
     * 着手マーク（{@code retry_count++}）と FAILED 化まで巻き戻し、バッチが同じイベントを無限に拾い続けた。
     * いまは着手と結果記録が別々の TX で確定し、再送はどの TX にも属さない。</p>
     */
    private void retryNotificationSend(ShiftBudgetRetryClaim claim) {
        Map<String, Object> payload = parsePayload(claim.payload());
        @SuppressWarnings("unchecked")
        List<Object> rawIds = (List<Object>) payload.get("user_ids");
        if (rawIds == null || rawIds.isEmpty()) {
            throw new IllegalStateException("NOTIFICATION_SEND payload has no user_ids");
        }
        List<Long> userIds = rawIds.stream().map(this::toLong).filter(Objects::nonNull).toList();
        if (userIds.isEmpty()) {
            throw new IllegalStateException("NOTIFICATION_SEND payload has no parsable user_ids");
        }
        String type = String.valueOf(payload.getOrDefault("type", "SHIFT_BUDGET_THRESHOLD_ALERT"));
        String title = String.valueOf(payload.getOrDefault("title", ""));
        String body = String.valueOf(payload.getOrDefault("body", ""));
        String sourceType = String.valueOf(payload.getOrDefault("source_type", "SHIFT_BUDGET_ALLOCATION"));
        Long sourceId = toLong(payload.get("source_id"));
        Long scopeId = toLong(payload.get("scope_id"));
        String actionUrl = (String) payload.get("action_url");
        // Issue #2908: 再送は保存済みの ja 固定文字列ではなく i18n キーから組み立て直す
        // （title / body はロケールファイルにキーが無いときのフォールバックとしてのみ使う）。
        // JSON 往復で Integer / Long / Double に化けるため threshold_percent は toLong で正規化する。
        Long thresholdPercent = toLong(payload.get("threshold_percent"));
        String titleKey = (String) payload.get("title_key");
        String bodyKey = (String) payload.get("body_key");

        // Codex 検分 P1-b: title_key / body_key は Issue #2908 で<b>後から</b>足したキーである。
        // この変更より前に永続化された PENDING / RETRYING の行には両方とも入っていない。
        // 必須にすると、アップグレードを境に未送信の通知がまとめて EXHAUSTED になって失われる。
        // 既存 payload にも入っている threshold_percent からキーを導出して救う。
        if ((titleKey == null || bodyKey == null) && thresholdPercent != null) {
            int percent = thresholdPercent.intValue();
            log.info("F08.7 リトライ: 旧形式 payload（i18n キー無し）を threshold_percent={} から補完: id={}",
                    percent, claim.failedEventId());
            titleKey = titleKey != null ? titleKey : ShiftBudgetThresholdAlertMessages.TITLE_KEY;
            bodyKey = bodyKey != null ? bodyKey : ShiftBudgetThresholdAlertMessages.bodyKey(percent);
        }
        // threshold_percent すら無い payload（更に古い形 / 他経路で作られた行）は、
        // 保存済みの title / body をそのまま再送する（是正前と同じ挙動。失うよりは ja で届けるほうがよい）。
        if (titleKey == null || bodyKey == null) {
            log.warn("F08.7 リトライ: payload に i18n キーも threshold_percent も無いため"
                    + "保存済みの固定文言で再送する: id={}", claim.failedEventId());
        }

        notificationResendService.resend(
                userIds, type, titleKey, bodyKey,
                thresholdPercent == null ? null : thresholdPercent.intValue(),
                title, body, sourceType, sourceId, scopeId, actionUrl);
    }

    private Map<String, Object> parsePayload(String payloadJson) {
        try {
            return objectMapper.readValue(
                    payloadJson, new TypeReference<Map<String, Object>>() {
                    });
        } catch (Exception e) {
            throw new IllegalStateException("Failed to parse payload: " + e.getMessage(), e);
        }
    }

    private Long toLong(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(o.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String formatError(Throwable t) {
        String msg = t.getClass().getSimpleName() + ": " + t.getMessage();
        if (t instanceof ShiftBudgetNotificationResendService.FailedRecipientsException) {
            for (Throwable suppressed : t.getSuppressed()) {
                msg += " (payload progress update failed: " + suppressed.getClass().getSimpleName()
                        + ": " + suppressed.getMessage() + ")";
            }
        }
        return msg.length() > 4000 ? msg.substring(0, 4000) : msg;
    }

    /** ステータス遷移の整合性検証用（テスト等）。 */
    public boolean isTerminal(ShiftBudgetFailedEventStatus status) {
        return status == ShiftBudgetFailedEventStatus.SUCCEEDED
                || status == ShiftBudgetFailedEventStatus.MANUAL_RESOLVED
                || status == ShiftBudgetFailedEventStatus.EXHAUSTED;
    }
}
