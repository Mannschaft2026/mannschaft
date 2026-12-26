package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetFailedEventType;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.FailedEventResponse;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetFailedEventEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetFailedEventRepository;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal.ExecutionKey;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetReservedPublicationRecord.RateProblem;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static java.util.Map.entry;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import org.springframework.beans.factory.annotation.Qualifier;

/**
 * F08.7 Phase 10-β: 通知失敗 / hook 失敗イベントの記録 + リトライ + 管理 API サービス。
 *
 * <p>9-δ AFTER_COMMIT hook の swallow パターンを補完する。失敗イベントを永続化し、
 * {@link com.mannschaft.app.shiftbudget.batch.ShiftBudgetRetryBatchJob} が
 * 15 分毎に {@code retry_count < 3} まで再実行する。
 * EXHAUSTED 化したものは管理 API で個別再実行 / 手動補正済マーク可能。</p>
 *
 * <p>CMP-260909-2152 β2: 再試行の実行は TX の外（段取り役 {@link ShiftBudgetFailedEventRetryCoordinator}・
 * {@link ShiftBudgetRetryExecutor}）で行い、本サービスは着手（{@link #claim}）と結果記録（{@link #recordResult}）を
 * それぞれ独立した短い TX で確定させる。実行中に行ロックも TX も握らないため、実行中の行をバッチは待たずに飛ばし、
 * 手動の二重実行はリース（{@link #RETRY_LEASE}）内なら 409 で拒否する。</p>
 *
 * <p>権限:</p>
 * <ul>
 *   <li>list: {@code BUDGET_VIEW}</li>
 *   <li>retry（{@link ShiftBudgetFailedEventRetryCoordinator}）: {@code BUDGET_ADMIN}（{@link #requireBudgetAdmin}）</li>
 *   <li>markManualResolved: {@code BUDGET_ADMIN}</li>
 *   <li>recordFailure: 既存 hook 内部から呼ばれる（権限チェック不要、システム経路）</li>
 * </ul>
 */
@Slf4j
@Service
@Transactional(readOnly = true)
public class ShiftBudgetFailedEventService {

    /** 一覧の最大ページサイズ。 */
    private static final int MAX_PAGE_SIZE = 100;
    private static final int PUBLICATION_RATE_FAILURE_SCHEMA = 2;

    /**
     * 再試行の実行中リース。{@code RETRYING} の行は最終着手（{@code last_retried_at}）からこの時間が経つまで再着手できない
     * （実行者が落ちて放置された行は、リース切れ後に手動・バッチのどちらからでも再着手できる）。
     * バッチの再実行間隔（{@code ShiftBudgetRetryBatchJob#RETRY_INTERVAL}）と同じ長さにそろえる。
     */
    public static final Duration RETRY_LEASE = Duration.ofMinutes(10);

    private final ShiftBudgetFailedEventRepository repository;
    private final ShiftBudgetFeatureService featureService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final AuditLogService auditLogService;
    private final ObjectMapper objectMapper;
    /** リース判定の「今」（業務壁時計。{@code last_retried_at} を書く Entity の既定 TZ と同じ JST）。 */
    private final Clock wallClock;

    @Autowired
    public ShiftBudgetFailedEventService(
            ShiftBudgetFailedEventRepository repository,
            ShiftBudgetFeatureService featureService,
            AccessControlService accessControlService,
            ScopeContentAccessGate scopeContentAccessGate,
            AuditLogService auditLogService,
            ObjectMapper objectMapper,
            @Qualifier("wallClock") Clock wallClock) {
        this.repository = repository;
        this.featureService = featureService;
        this.accessControlService = accessControlService;
        this.scopeContentAccessGate = scopeContentAccessGate;
        this.auditLogService = auditLogService;
        this.objectMapper = objectMapper;
        this.wallClock = wallClock;
    }

    /**
     * 失敗イベントを記録する（既存 hook の swallow 箇所から呼ばれる）。
     *
     * <p>独立トランザクション ({@link Propagation#REQUIRES_NEW}) で動作させ、
     * 呼び出し側の AFTER_COMMIT hook の例外伝播 / 失敗が記録自体を巻き戻さないようにする。</p>
     *
     * <p>本メソッド自体が例外を出した場合は呼び出し側 (Listener) で握りつぶされる前提。
     * フォレンジック保証として ERROR ログだけは確実に出す。</p>
     *
     * @param organizationId 組織 ID
     * @param eventType      イベント種別
     * @param sourceId       ソース ID（allocation_id / alert_id 等）。NULL 可
     * @param payload        再実行用ペイロード（任意の Map、JSON にシリアライズして格納）
     * @param errorMessage   失敗時のエラーメッセージ
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ShiftBudgetFailedEventEntity recordFailure(Long organizationId,
                                                     ShiftBudgetFailedEventType eventType,
                                                     Long sourceId,
                                                     Map<String, Object> payload,
                                                     String errorMessage) {
        return save(organizationId, eventType, sourceId, payload, errorMessage);
    }

    /**
     * 失敗イベントを呼び出し側の業務 TX の中で記録する（{@link Propagation#MANDATORY}。TX が無ければ例外）。
     *
     * <p>業務の変更（例: 締めの Prepare での勤務枠移動による取消）と同時に確定させたい記録に使う。業務 TX がロールバックすれば
     * 記録も残らない（実際には起きていない変更を通知しない。CMP-260909-2152 r16 P3-4）。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordFailureInCurrentTransaction(Long organizationId, ShiftBudgetFailedEventType eventType, Long sourceId,
                                                  Map<String, Object> payload, String errorMessage) {
        save(organizationId, eventType, sourceId, payload, errorMessage);
    }

    /**
     * 業務 TX の中で「起票待ち」の行（PENDING・retry_count 0・診断なし）を保存し、ID を返す。
     *
     * <p>コミット後の処理がプロセス停止で実行されなくても、行が残るので再試行バッチが拾える。成功したら
     * {@link #discardUnstarted} で取り下げ、失敗したら {@link #noteUnstartedFailure} で同じ行に診断を書く。</p>
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Long recordPendingInCurrentTransaction(Long organizationId, ShiftBudgetFailedEventType eventType, Long sourceId,
                                                  Map<String, Object> payload) {
        return save(organizationId, eventType, sourceId, payload, null).getId();
    }

    /** 起票待ちの行を取り下げる。まだ誰も着手していない（PENDING かつ retry_count 0）ときだけ削除する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void discardUnstarted(Long failedEventId) {
        repository.deleteUnstarted(failedEventId);
    }

    /** 起票待ちの行に診断を書く。まだ誰も着手していない（PENDING かつ retry_count 0）ときだけ書き、状態は変えない。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void noteUnstartedFailure(Long failedEventId, String errorMessage) {
        repository.noteUnstartedFailure(failedEventId, truncate(errorMessage));
    }

    /** 勤務枠の台帳確定と同時に相関情報を保存する。相関を保存できない場合は確定を戻す。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void recordPublicationRateFailureInCurrentTransaction(
            ExecutionKey execution, long teamId, long slotId, long userId, LocalDate slotDate,
            long allocationId, long organizationId, RateProblem reason) {
        Objects.requireNonNull(execution);
        Objects.requireNonNull(slotDate);
        Objects.requireNonNull(reason);
        if (teamId <= 0 || slotId <= 0 || userId <= 0 || allocationId <= 0 || organizationId <= 0) {
            throw new IllegalArgumentException("公開勤務枠の時給不備の識別子が不正です");
        }
        var payload = Map.ofEntries(
                entry("schema_version", PUBLICATION_RATE_FAILURE_SCHEMA),
                entry("execution_id", execution.executionId().toString()),
                entry("shift_schedule_id", execution.scheduleId()), entry("publication_generation", execution.generation()),
                entry("team_id", teamId), entry("slot_id", slotId), entry("user_id", userId),
                entry("slot_date", slotDate.toString()), entry("reason", reason.name()),
                entry("allocation_id", allocationId), entry("organization_id", organizationId));
        try {
            saveSerialized(organizationId, ShiftBudgetFailedEventType.CONSUMPTION_RECORD, execution.scheduleId(),
                    objectMapper.writeValueAsString(payload),
                    "hourly rate " + reason + ": slot=" + slotId + ", user=" + userId);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("公開勤務枠の時給不備を保存できません", e);
        }
    }

    public record PublicationRateFailure(long organizationId, long slotId, long userId, RateProblem reason) {}

    /** 直前にコミットした時給不備を所有側のプライマリで読む。補正済み行も照合対象に含める。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<PublicationRateFailure> readPublicationRateFailures(
            UUID executionId, long scheduleId, long generation, Set<Long> organizationIds) {
        var execution = new ExecutionKey(executionId, scheduleId, generation);
        Set<Long> organizations = Set.copyOf(organizationIds);
        if (organizations.stream().anyMatch(id -> id <= 0)) {
            throw new IllegalArgumentException("公開勤務枠の時給不備の組織IDが不正です");
        }
        if (organizations.isEmpty()) {
            return List.of();
        }
        return repository.findPublicationRateFailures(execution.executionId().toString(), execution.scheduleId(),
                        execution.generation(), PUBLICATION_RATE_FAILURE_SCHEMA, organizations).stream()
                .map(this::readPublicationRateFailure).toList();
    }

    private PublicationRateFailure readPublicationRateFailure(ShiftBudgetFailedEventEntity saved) {
        try {
            JsonNode payload = objectMapper.readTree(saved.getPayload());
            long organizationId = readPositiveId(payload.path("organization_id"));
            if (organizationId != saved.getOrganizationId()) {
                throw new IllegalArgumentException("時給不備の組織が一致しません");
            }
            return new PublicationRateFailure(organizationId, readPositiveId(payload.path("slot_id")),
                    readPositiveId(payload.path("user_id")), RateProblem.valueOf(payload.path("reason").asText()));
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new IllegalStateException("公開勤務枠の時給不備を照合できません: eventId=" + saved.getId(), e);
        }
    }

    private static long readPositiveId(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() <= 0) {
            throw new IllegalArgumentException("時給不備の識別子が不正です");
        }
        return value.longValue();
    }

    private ShiftBudgetFailedEventEntity save(Long organizationId, ShiftBudgetFailedEventType eventType, Long sourceId,
                                              Map<String, Object> payload, String errorMessage) {
        String payloadJson;
        try {
            payloadJson = objectMapper.writeValueAsString(payload != null ? payload : Map.of());
        } catch (JsonProcessingException e) {
            log.warn("F08.7 失敗イベント記録: payload JSON シリアライズ失敗 → 空オブジェクトで継続: orgId={}, eventType={}",
                    organizationId, eventType, e);
            payloadJson = "{}";
        }

        return saveSerialized(organizationId, eventType, sourceId, payloadJson, errorMessage);
    }

    private ShiftBudgetFailedEventEntity saveSerialized(Long organizationId, ShiftBudgetFailedEventType eventType,
                                                        Long sourceId, String payloadJson, String errorMessage) {
        ShiftBudgetFailedEventEntity entity = ShiftBudgetFailedEventEntity.builder()
                .organizationId(organizationId)
                .eventType(eventType)
                .sourceId(sourceId)
                .payload(payloadJson)
                .errorMessage(truncate(errorMessage))
                .retryCount(0)
                .status(ShiftBudgetFailedEventStatus.PENDING)
                .build();
        ShiftBudgetFailedEventEntity saved = repository.save(entity);
        log.info("F08.7 失敗イベント記録: id={}, orgId={}, eventType={}, sourceId={}",
                saved.getId(), organizationId, eventType, sourceId);
        return saved;
    }

    /** 1 件を管理 API の形で読む（手動再試行の結果応答用。他組織・不在は 404）。 */
    public FailedEventResponse get(Long organizationId, Long failedEventId) {
        return repository.findById(failedEventId)
                .filter(e -> e.getOrganizationId().equals(organizationId))
                .map(FailedEventResponse::from)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_FOUND));
    }

    /**
     * 手動補正済マーク（管理 API、{@code BUDGET_ADMIN} 権限必須）。
     *
     * <p>運用者がDB直接補正やオフライン対応で問題を解消した後に、
     * MANUAL_RESOLVED 終端ステータスへ遷移させる。バッチは以後拾わない。</p>
     */
    @Transactional
    public FailedEventResponse markManualResolved(Long organizationId, Long failedEventId) {
        featureService.requireEnabled(organizationId);
        requireBudgetAdmin(organizationId);

        ShiftBudgetFailedEventEntity entity = repository.findForUpdate(failedEventId, organizationId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_FOUND));

        Long currentUserId = SecurityUtils.getCurrentUserId();
        entity.markManualResolved();
        ShiftBudgetFailedEventEntity saved = repository.save(entity);

        auditLogService.record(
                "FAILED_EVENT_RESOLVED",
                currentUserId, null,
                null, organizationId,
                null, null, null,
                String.format("{\"failed_event_id\":%d,\"event_type\":\"%s\",\"resolved_by\":%d}",
                        failedEventId, saved.getEventType(), currentUserId));

        log.info("F08.7 失敗イベント手動補正済マーク: id={}, ackBy={}", failedEventId, currentUserId);
        return FailedEventResponse.from(saved);
    }

    /**
     * CMP-260909-2152 β2: 再試行の着手権を取る（手動・バッチの段取り役が共通で使う）。
     *
     * <p>自 TX（{@link Propagation#REQUIRES_NEW}）で行を排他ロックし、着手できる状態なら RETRYING＋retry_count++（＋最終着手時刻）に
     * してコミットし、試行番号（着手後の retry_count）を返す。着手できる状態は、再試行対応の種別で、SUCCEEDED / MANUAL_RESOLVED
     * ではなく、RETRYING ならリース（{@link #RETRY_LEASE}）が切れていること。それ以外は 409（{@code FAILED_EVENT_NOT_RETRIABLE}）。
     * 同時に 2 本が着手しても、後着は先着のコミットを待ってから最新行を読むので 409 になる。</p>
     *
     * @param failedEventId 失敗イベント ID
     * @return 着手権（試行番号つき）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ShiftBudgetRetryClaim claim(Long failedEventId) {
        ShiftBudgetFailedEventEntity entity = repository.findByIdForUpdate(failedEventId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_FOUND));
        return markClaimed(entity);
    }

    /**
     * 手動再試行の着手権を取る（組織の一致も同じロック下で確かめる。他組織・不在は 404）。
     *
     * @see #claim(Long)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ShiftBudgetRetryClaim claimForManualRetry(Long organizationId, Long failedEventId) {
        ShiftBudgetFailedEventEntity entity = repository.findForUpdate(failedEventId, organizationId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_FOUND));
        return markClaimed(entity);
    }

    /**
     * バッチが候補を取得した時点の世代（状態・試行回数・最終着手時刻）のままの場合に限り着手権を取る。
     *
     * <p>候補の取得から着手までの間に手動再試行・手動補正・別バッチが行を進めていれば 409（{@code FAILED_EVENT_NOT_RETRIABLE}）で、
     * 行は変えない（古い候補で二重に実行しない）。</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ShiftBudgetRetryClaim claimIfUnchanged(Long failedEventId, ShiftBudgetFailedEventStatus expectedStatus,
                                                  Integer expectedRetryCount, LocalDateTime expectedLastRetriedAt) {
        ShiftBudgetFailedEventEntity entity = repository.findByIdForUpdate(failedEventId)
                .orElseThrow(() -> new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_FOUND));
        if (entity.getStatus() != expectedStatus
                || !Objects.equals(entity.getRetryCount(), expectedRetryCount)
                || !Objects.equals(entity.getLastRetriedAt(), expectedLastRetriedAt)) {
            throw new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_RETRIABLE);
        }
        return markClaimed(entity);
    }

    private ShiftBudgetRetryClaim markClaimed(ShiftBudgetFailedEventEntity entity) {
        if (!ShiftBudgetRetryExecutor.canRetryManually(entity) || isLeaseHeld(entity)) {
            throw new BusinessException(ShiftBudgetErrorCode.FAILED_EVENT_NOT_RETRIABLE);
        }
        entity.markRetrying();
        ShiftBudgetFailedEventEntity saved = repository.saveAndFlush(entity);
        log.info("F08.7 失敗イベント再試行に着手: id={}, attempt={}", saved.getId(), saved.getRetryCount());
        return new ShiftBudgetRetryClaim(saved.getId(), saved.getOrganizationId(), saved.getEventType(),
                saved.getSourceId(), saved.getPayload(), saved.getRetryCount());
    }

    /** RETRYING で、最終着手からリースが切れていない（誰かが実行中とみなす）。 */
    private boolean isLeaseHeld(ShiftBudgetFailedEventEntity entity) {
        if (entity.getStatus() != ShiftBudgetFailedEventStatus.RETRYING || entity.getLastRetriedAt() == null) {
            return false;
        }
        return !entity.getLastRetriedAt().isBefore(LocalDateTime.now(wallClock).minus(RETRY_LEASE));
    }

    /**
     * CMP-260909-2152 β2: 再試行の結果を条件付きで記録する。
     *
     * <p>自 TX（{@link Propagation#REQUIRES_NEW}）で行を排他ロックし、{@code status='RETRYING' AND retry_count=attempt}
     * のときだけ結果を書く（成功は SUCCEEDED、失敗は PENDING、上限到達なら EXHAUSTED。初回診断 {@code error_message} は保持する）。
     * 条件に合わなければ（後から着手した実行がある・手動補正済み）結果を捨ててログを残し false を返す。
     * 旧実行が新実行の結果や手動解決を上書きしない。</p>
     *
     * @param failedEventId 失敗イベント ID
     * @param attempt       claim で得た試行番号
     * @param succeeded     実行が成功したか
     * @param errorMessage  失敗時のエラー（成功時は null。初回診断があれば上書きしない）
     * @param replacementPayload 次回の再試行で使う payload（通知の未送信者だけに絞る等）。変えないなら null
     * @return 記録が反映されたら true、条件不一致で破棄したら false
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean recordResult(Long failedEventId, int attempt, boolean succeeded, String errorMessage,
                                String replacementPayload) {
        ShiftBudgetFailedEventEntity entity = repository.findByIdForUpdate(failedEventId).orElse(null);
        if (entity == null || entity.getStatus() != ShiftBudgetFailedEventStatus.RETRYING
                || entity.getRetryCount() == null || entity.getRetryCount() != attempt) {
            log.warn("F08.7 再試行の結果を破棄（後続の着手または手動補正が先行）: id={}, attempt={}, succeeded={}, "
                            + "currentStatus={}, currentRetryCount={}, error={}",
                    failedEventId, attempt, succeeded, entity == null ? null : entity.getStatus(),
                    entity == null ? null : entity.getRetryCount(), errorMessage);
            return false;
        }
        if (replacementPayload != null) {
            entity.replacePayload(replacementPayload);
        }
        if (succeeded) {
            entity.markSucceeded();
        } else {
            entity.markFailed(truncate(errorMessage), ShiftBudgetRetryExecutor.MAX_RETRY);
        }
        repository.save(entity);
        return true;
    }

    /** 一覧取得（管理 API、{@code BUDGET_VIEW} 権限必須）。{@code status} が null なら全件。 */
    public List<FailedEventResponse> list(Long organizationId,
                                          ShiftBudgetFailedEventStatus status,
                                          int page, int size) {
        featureService.requireEnabled(organizationId);
        requireBudgetView(organizationId);

        int safeSize = Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
        int safePage = Math.max(page, 0);
        Pageable pageable = PageRequest.of(safePage, safeSize);

        List<ShiftBudgetFailedEventEntity> entities = (status == null)
                ? repository.findByOrganizationId(organizationId, pageable)
                : repository.findByOrganizationIdAndStatus(organizationId, status, pageable);

        return entities.stream().map(FailedEventResponse::from).toList();
    }

    private void requireBudgetView(Long organizationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        if (!accessControlService.isSystemAdmin(currentUserId)
                && !hasOrgPermission(currentUserId, organizationId, "BUDGET_VIEW")) {
            throw new BusinessException(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED);
        }
    }

    /** {@code BUDGET_ADMIN}（または SYSTEM_ADMIN）でなければ 403。手動再試行の段取り役からも呼ぶ。 */
    public void requireBudgetAdmin(Long organizationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        if (!accessControlService.isSystemAdmin(currentUserId)
                && !hasOrgPermission(currentUserId, organizationId, "BUDGET_ADMIN")) {
            throw new BusinessException(ShiftBudgetErrorCode.BUDGET_ADMIN_REQUIRED);
        }
    }

    private boolean hasOrgPermission(Long userId, Long organizationId, String permissionName) {
        if (!scopeContentAccessGate.canAccessScopeContent(userId, organizationId, "ORGANIZATION")) {
            return false;
        }
        return accessControlService.hasPermission(userId, organizationId, "ORGANIZATION", permissionName);
    }

    /** error_message TEXT カラム保護のため最大 4000 文字でカット。 */
    private String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() > 4000 ? s.substring(0, 4000) : s;
    }
}
