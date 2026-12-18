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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * F08.7 Phase 10-β: 失敗イベントの再実行アダプタ。
 *
 * <p>{@link ShiftBudgetFailedEventEntity#getEventType()} ごとに、
 * 対応する Service / Helper を呼び出して元処理を再試行する。</p>
 *
 * <p>サービス間の循環依存（{@link ShiftBudgetFailedEventService} ↔ 再実行対象の各 Service）を
 * 切るため、本クラスを別 Component として分離している。</p>
 *
 * <p>各実行は独立トランザクション ({@link Propagation#REQUIRES_NEW}) で動かし、
 * 1 件の失敗が他のリトライ処理を巻き戻さないようにする。</p>
 *
 * <p>CMP-260909-2152（Codex r3 P1-A）: {@code THRESHOLD_ALERT}／{@code WORKFLOW_START} の再試行も、ほかの入口と同じく
 * 月次締め後訂正を反映した<b>訂正後の消化額</b>で閾値を判定する。訂正差額は budget の値なので、再試行の TX に入る前
 * （{@link #execute} の冒頭、TX の外）で、訂正差額と消化額を同じ時点で整合させて判定し（Codex r8 P1）、判定結果だけを TX の中へ持ち込む（TX の中で他ドメインを呼ばない）。
 * TX の入口を注釈ではなく {@link TransactionTemplate} で開くのはそのため。</p>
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
    private final PlatformTransactionManager transactionManager;

    /**
     * 呼び出し元が選んだ世代の失敗イベントを再実行する。
     *
     * <p>閾値の再判定に使う訂正差額を TX の外で読み、そのあと独立トランザクション（REQUIRES_NEW）で再実行する。</p>
     *
     * @return 成功 true / 失敗（再試行待ち or EXHAUSTED）false
     */
    public boolean execute(ShiftBudgetFailedEventEntity snapshot) {
        ThresholdOutcome outcome = thresholdOutcomeOf(snapshot);
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return Boolean.TRUE.equals(template.execute(status -> executeInTransaction(snapshot, outcome)));
    }

    /**
     * 閾値の再判定の結果（TX の外で、訂正差額と消化額を同じ時点で整合させて判定済み。Codex r8 P1）。
     * 判定できなかった（判定中に訂正が続いた等）ときは {@code failure} を持ち、TX の中で失敗として記録する。
     */
    private record ThresholdOutcome(ThresholdAlertEvaluationService.Decision decision, RuntimeException failure) {
        static final ThresholdOutcome NONE = new ThresholdOutcome(null, null);
    }

    /**
     * 閾値の再判定の対象割当について、訂正差額と消化額を同じ時点で整合させた判定（副作用なし）。対象割当の無い種別・
     * payload を読めない行は判定しない（実行時に従来どおり失敗として記録される）。
     */
    private ThresholdOutcome thresholdOutcomeOf(ShiftBudgetFailedEventEntity snapshot) {
        Long allocationId = switch (snapshot.getEventType() == null ? ShiftBudgetFailedEventType.NOTIFICATION_SEND
                : snapshot.getEventType()) {
            case THRESHOLD_ALERT -> snapshot.getSourceId();
            case WORKFLOW_START -> allocationIdOfPayload(snapshot);
            default -> null;
        };
        if (allocationId == null) {
            return ThresholdOutcome.NONE;
        }
        try {
            return new ThresholdOutcome(thresholdAlertEvaluationService.consistentDecision(allocationId), null);
        } catch (RuntimeException e) {
            return new ThresholdOutcome(null, e);
        }
    }

    private Long allocationIdOfPayload(ShiftBudgetFailedEventEntity snapshot) {
        try {
            return toLong(parsePayload(snapshot).get("allocation_id"));
        } catch (IllegalStateException e) {
            return null;
        }
    }

    private boolean executeInTransaction(ShiftBudgetFailedEventEntity snapshot, ThresholdOutcome outcome) {
        ShiftBudgetFailedEventEntity entity = repository.findForUpdate(snapshot.getId(), snapshot.getOrganizationId())
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_FOUND));
        if (!sameGeneration(snapshot, entity) || !canRetryManually(entity)) {
            throw new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_RETRIABLE);
        }
        // 着手マーク（PENDING → RETRYING + retry_count++ + last_retried_at セット）
        entity.markRetrying();
        repository.saveAndFlush(entity);

        try {
            switch (entity.getEventType()) {
                case THRESHOLD_ALERT -> retryThresholdAlert(entity, outcome);
                case WORKFLOW_START -> retryWorkflowStart(entity, outcome);
                case NOTIFICATION_SEND -> retryNotificationSend(entity);
                default -> throw new IllegalStateException(
                        "Unknown event type: " + entity.getEventType());
            }
            entity.markSucceeded();
            repository.save(entity);
            log.info("F08.7 リトライ成功: id={}, eventType={}", entity.getId(), entity.getEventType());
            return true;
        } catch (Exception e) {
            log.error("F08.7 リトライ失敗: id={}, eventType={}, retryCount={}",
                    entity.getId(), entity.getEventType(), entity.getRetryCount(), e);
            if (entity.getEventType() == ShiftBudgetFailedEventType.NOTIFICATION_SEND
                    && e instanceof ShiftBudgetNotificationResendService.FailedRecipientsException partialFailure) {
                retainFailedRecipients(entity, partialFailure);
            }
            entity.markFailed(formatError(e), MAX_RETRY);
            repository.save(entity);
            return false;
        }
    }

    private void retainFailedRecipients(ShiftBudgetFailedEventEntity entity,
                                        ShiftBudgetNotificationResendService.FailedRecipientsException failure) {
        try {
            Map<String, Object> payload = parsePayload(entity);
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
            entity.replacePayload(objectMapper.writeValueAsString(payload));
        } catch (Exception payloadFailure) {
            // 進捗を書けない場合は元payloadを保ち、次回に未送信者を失わないよう失敗理由へ併記する。
            failure.addSuppressed(payloadFailure);
            log.error("F08.7 通知再送の受信者進捗をpayloadへ保存できない: id={}", entity.getId(), payloadFailure);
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

    private void retryThresholdAlert(ShiftBudgetFailedEventEntity entity, ThresholdOutcome outcome) {
        Long allocationId = entity.getSourceId();
        if (allocationId == null) {
            throw new IllegalStateException("THRESHOLD_ALERT failed event has no source_id");
        }
        fireOutcome(outcome);
    }

    /** TX の外で整合させた判定の副作用を実行する。判定できなかったなら失敗として記録させる。 */
    private void fireOutcome(ThresholdOutcome outcome) {
        if (outcome.failure() != null) {
            throw outcome.failure();
        }
        thresholdAlertEvaluationService.fireDecision(outcome.decision());
    }

    private void retryWorkflowStart(ShiftBudgetFailedEventEntity entity, ThresholdOutcome outcome) {
        // WORKFLOW_START のリトライは閾値再評価と同じ allocation 経路で行う。
        // tryStartWorkflow は既に発火済 alert に対しては UNIQUE で skip されるため冪等。
        Map<String, Object> payload = parsePayload(entity);
        Long allocationId = toLong(payload.get("allocation_id"));
        if (allocationId == null) {
            throw new IllegalStateException("WORKFLOW_START payload has no allocation_id");
        }
        fireOutcome(outcome);
    }

    /**
     * {@code NOTIFICATION_SEND} 失敗イベントの再実行（Issue #2990 L13 で是正）。
     *
     * <p>再送そのものは {@link ShiftBudgetNotificationResendService}（監査済み例外・
     * {@code NOT_SUPPORTED}）へ委譲する。是正前はここで
     * {@code notificationHelper.notifyAll(...)} を直接呼んでおり、その下流の
     * {@code createNotification}（{@code REQUIRED}）が {@link #execute} のトランザクションへ
     * 参加していたため、通知の DB 例外が rollback-only を立てて
     * <b>着手マーク（{@code retry_count++}）も FAILED 化も commit 時に消えていた</b>
     * （＝リトライ回数が積み上がらず、バッチが同じイベントを無限に拾い続ける）。
     * 委譲先の {@code NOT_SUPPORTED} が本メソッドのトランザクションを中断するため、
     * いまは失敗しても {@link #execute} の catch が記録した結果が確実にコミットされる。</p>
     */
    private void retryNotificationSend(ShiftBudgetFailedEventEntity entity) {
        Map<String, Object> payload = parsePayload(entity);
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
                    percent, entity.getId());
            titleKey = titleKey != null ? titleKey : ShiftBudgetThresholdAlertMessages.TITLE_KEY;
            bodyKey = bodyKey != null ? bodyKey : ShiftBudgetThresholdAlertMessages.bodyKey(percent);
        }
        // threshold_percent すら無い payload（更に古い形 / 他経路で作られた行）は、
        // 保存済みの title / body をそのまま再送する（是正前と同じ挙動。失うよりは ja で届けるほうがよい）。
        if (titleKey == null || bodyKey == null) {
            log.warn("F08.7 リトライ: payload に i18n キーも threshold_percent も無いため"
                    + "保存済みの固定文言で再送する: id={}", entity.getId());
        }

        notificationResendService.resend(
                userIds, type, titleKey, bodyKey,
                thresholdPercent == null ? null : thresholdPercent.intValue(),
                title, body, sourceType, sourceId, scopeId, actionUrl);
    }

    private Map<String, Object> parsePayload(ShiftBudgetFailedEventEntity entity) {
        try {
            return objectMapper.readValue(
                    entity.getPayload(), new TypeReference<Map<String, Object>>() {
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
