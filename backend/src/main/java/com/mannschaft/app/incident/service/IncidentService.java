package com.mannschaft.app.incident.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.incident.AssigneeType;
import com.mannschaft.app.incident.IncidentErrorCode;
import com.mannschaft.app.incident.IncidentScopeType;
import com.mannschaft.app.incident.IncidentStatus;
import com.mannschaft.app.incident.IncidentTransitionPolicy;
import com.mannschaft.app.incident.entity.IncidentAssignmentEntity;
import com.mannschaft.app.incident.entity.IncidentCategoryEntity;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.entity.IncidentStatusHistoryEntity;
import com.mannschaft.app.incident.event.IncidentAssignedEvent;
import com.mannschaft.app.incident.event.IncidentReportedEvent;
import com.mannschaft.app.incident.event.IncidentStatusChangedEvent;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
import com.mannschaft.app.incident.repository.IncidentCategoryRepository;
import com.mannschaft.app.incident.repository.IncidentRepository;
import com.mannschaft.app.incident.repository.IncidentStatusHistoryRepository;
import com.mannschaft.app.incident.service.IncidentAccessGuard.IncidentActor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * インシデント管理サービス。
 * インシデントの報告・取得・更新・ステータス変更・アサイン・削除を担う。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class IncidentService {

    private final IncidentRepository incidentRepository;
    private final IncidentCategoryRepository categoryRepository;
    private final IncidentAssignmentRepository assignmentRepository;
    private final IncidentStatusHistoryRepository statusHistoryRepository;
    private final DomainEventPublisher eventPublisher;

    /**
     * 認可根治戦役 Wave3-B3: incident ドメイン全体（authz呼び皆無）への認可敷設で使用する。
     * 閲覧系は {@code checkMembership}、変更系は {@code checkAdminOrAbove}／
     * {@code checkOwnerOrAdmin} を用いる（手本: committee/pointcard）。
     */
    private final AccessControlService accessControlService;
    private final IncidentAccessGuard incidentAccessGuard;
    /** 在籍確認の入口。非公開チームの上限（F00 §20）を含む共通の門。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    // ========================================
    // DTOクラス定義
    // ========================================

    /** インシデント報告リクエスト */
    public record ReportIncidentRequest(
            String scopeType,
            Long scopeId,
            Long categoryId,
            String title,
            String description,
            String priority
    ) {}

    /** インシデント更新リクエスト */
    public record UpdateIncidentRequest(
            String title,
            String description,
            String priority
    ) {}

    /** 担当者アサインリクエスト */
    public record AssignIncidentRequest(
            Long assigneeId,
            String assigneeType
    ) {}

    /** 担当者（USER）の表示情報。担当者候補の応答にも使う。{@code displayName} は名前を引けないとき null。 */
    public record IncidentAssigneeResponse(Long userId, String displayName) {}

    /**
     * インシデントレスポンス（主要フィールドすべて含む）。
     *
     * <p>{@code assignees} は表示名の解決が要るため、このサービスは空で返し、
     * Controller が {@link IncidentAssigneeFacade#withAssignees} で埋める。</p>
     */
    public record IncidentResponse(
            Long id,
            String scopeType,
            Long scopeId,
            Long categoryId,
            String title,
            String description,
            String status,
            String priority,
            LocalDateTime slaDeadline,
            Boolean isSlaBreached,
            Long reportedBy,
            Long workflowRequestId,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            /* 呼び出した人が今選べる遷移先（IncidentStatus の宣言順）。無ければ空 */
            List<String> allowedTransitions,
            /* 呼び出した人がタイトル・説明・優先度を更新できるか */
            boolean canEdit,
            List<IncidentAssigneeResponse> assignees
    ) {
        static IncidentResponse from(IncidentEntity entity, IncidentActor actor) {
            List<String> allowedTransitions = IncidentStatus.parse(entity.getStatus())
                    .map(from -> IncidentTransitionPolicy.allowedTransitions(from, actor.transitionRoles()))
                    .orElse(List.of())
                    .stream().map(IncidentStatus::name).toList();
            return new IncidentResponse(
                    entity.getId(),
                    entity.getScopeType(),
                    entity.getScopeId(),
                    entity.getCategoryId(),
                    entity.getTitle(),
                    entity.getDescription(),
                    entity.getStatus(),
                    entity.getPriority(),
                    entity.getSlaDeadline(),
                    entity.getIsSlaBreached(),
                    entity.getReportedBy(),
                    entity.getWorkflowRequestId(),
                    entity.getCreatedAt(),
                    entity.getUpdatedAt(),
                    allowedTransitions,
                    actor.canEdit(),
                    List.of()
            );
        }

        IncidentResponse withAssignees(List<IncidentAssigneeResponse> newAssignees) {
            return new IncidentResponse(id, scopeType, scopeId, categoryId, title, description, status, priority,
                    slaDeadline, isSlaBreached, reportedBy, workflowRequestId, createdAt, updatedAt,
                    allowedTransitions, canEdit, newAssignees);
        }
    }

    /** インシデントサマリーレスポンス（一覧表示用） */
    public record IncidentSummaryResponse(
            Long id,
            String title,
            String status,
            String priority,
            LocalDateTime slaDeadline,
            Boolean isSlaBreached,
            Long reportedBy,
            LocalDateTime createdAt
    ) {
        public static IncidentSummaryResponse from(IncidentEntity entity) {
            return new IncidentSummaryResponse(
                    entity.getId(),
                    entity.getTitle(),
                    entity.getStatus(),
                    entity.getPriority(),
                    entity.getSlaDeadline(),
                    entity.getIsSlaBreached(),
                    entity.getReportedBy(),
                    entity.getCreatedAt()
            );
        }
    }

    // ========================================
    // 公開メソッド
    // ========================================

    /**
     * インシデントを報告する。
     * カテゴリIDが指定された場合、SLA期限をカテゴリのslaHoursから算出する。
     * IncidentReportedEventを発行する。
     *
     * @param reportedBy 報告者ユーザーID
     * @param req        報告リクエスト
     * @return 作成したインシデントレスポンス
     */
    @Transactional
    public IncidentResponse reportIncident(Long reportedBy, ReportIncidentRequest req) {
        IncidentScopeType.requireValid(req.scopeType());
        // 認可: MEMBER以上（scopeId/scopeTypeはリクエスト由来。BOLA対象IDが無いため通常の在籍確認）。
        // 他人の中身を返さず、報告者自身の入力だけを保存して返す書き込みなので checkMembershipForWrite（403 COMMON_002 のまま）。
        scopeContentAccessGate.checkMembershipForWrite(reportedBy, req.scopeId(), req.scopeType());

        // カテゴリ確認（同じスコープの有効なものだけ。理由は区別させない）とSLA期限算出
        LocalDateTime slaDeadline = null;
        if (req.categoryId() != null) {
            IncidentCategoryEntity category = categoryRepository
                    .findByIdAndScopeTypeAndScopeIdAndIsActiveTrueAndDeletedAtIsNull(
                            req.categoryId(), req.scopeType(), req.scopeId())
                    .orElseThrow(() -> new BusinessException(IncidentErrorCode.INCIDENT_001));
            slaDeadline = LocalDateTime.now().plusHours(category.getSlaHours());
        }

        // 優先度のバリデーション
        String priority = req.priority() != null ? req.priority() : "MEDIUM";
        try {
            com.mannschaft.app.incident.IncidentPriority.valueOf(priority);
        } catch (IllegalArgumentException e) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_004);
        }

        IncidentEntity entity = IncidentEntity.builder()
                .scopeType(req.scopeType())
                .scopeId(req.scopeId())
                .categoryId(req.categoryId())
                .title(req.title())
                .description(req.description())
                .status(IncidentStatus.REPORTED.name())
                .priority(priority)
                .slaDeadline(slaDeadline)
                .isSlaBreached(false)
                .reportedBy(reportedBy)
                .build();

        IncidentEntity saved = incidentRepository.save(entity);
        log.info("インシデント報告: id={}, scope={}/{}, title={}", saved.getId(),
                req.scopeType(), req.scopeId(), req.title());

        // IncidentReportedEvent発行
        eventPublisher.publish(new IncidentReportedEvent(
                saved.getId(),
                saved.getScopeType(),
                saved.getScopeId(),
                saved.getTitle(),
                saved.getPriority(),
                saved.getReportedBy(),
                reportedBy
        ));

        return toResponse(saved, reportedBy);
    }

    /**
     * インシデントを1件取得する。
     *
     * <p>認可: MEMBER以上。URL に scope が現れない ID 直指定 EP のため、entity を先に fetch し、
     * entity 由来の scope で認可判定する（BOLA是正）。非メンバーは存在秘匿のため 404 とする。</p>
     *
     * @param id     インシデントID
     * @param userId 呼び出しユーザーID
     * @return インシデントレスポンス
     */
    public IncidentResponse getIncident(Long id, Long userId) {
        IncidentEntity incident = findIncidentOrThrow(id);
        incidentAccessGuard.requireVisibleOrConceal(incident, userId);
        return toResponse(incident, userId);
    }

    /**
     * インシデント一覧をフィルタ検索する（ページング対応）。
     *
     * <p>認可: MEMBER以上。scopeId/scopeType はクエリパラメータ由来（BOLA対象IDが無いため
     * 通常の checkMembership。非メンバーは 403）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param status    ステータスフィルタ（null・空白の場合は全件。{@link IncidentStatus} に無い値は 400）
     * @param pageable  ページング情報
     * @param userId    呼び出しユーザーID
     * @return インシデントサマリーレスポンスのページ
     */
    public Page<IncidentSummaryResponse> listIncidents(
            String scopeType, Long scopeId, String status, Pageable pageable, Long userId) {
        IncidentScopeType.requireValid(scopeType);
        boolean canViewAll = incidentAccessGuard.requireListVisibility(userId, scopeId, scopeType);

        // CMP-028 Phase D: 全件ロード＋メモリページングを撤去し、status絞り込みも含めて
        // DB に Pageable を渡してページング・総件数算出させる。
        String normalizedStatus = (status != null && !status.isBlank()) ? status : null;
        if (normalizedStatus != null) {
            EnumInputParser.parse(IncidentStatus.class, normalizedStatus, "status");
        }
        Page<IncidentEntity> page = incidentRepository.findVisibleByScopeTypeAndScopeIdAndStatus(
                scopeType, scopeId, normalizedStatus, userId, canViewAll, pageable);

        return page.map(IncidentSummaryResponse::from);
    }

    /**
     * インシデントのtitle/description/priorityを更新する。
     *
     * <p>認可: ADMIN または報告者本人。entity 由来 scope に非所属なら存在秘匿のため 404、
     * 所属しているが報告者でも ADMIN でもない場合は 403。可否は応答の {@code canEdit} と同じ判定。</p>
     *
     * @param id     インシデントID
     * @param userId 操作者ユーザーID
     * @param req    更新リクエスト
     * @return 更新後インシデントレスポンス
     */
    @Transactional
    public IncidentResponse updateIncident(Long id, Long userId, UpdateIncidentRequest req) {
        IncidentEntity incident = findIncidentOrThrow(id);
        if (!requireActorOrConceal(incident, userId).canEdit()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        if (req.title() != null || req.description() != null) {
            incident.updateDetails(
                    req.title() != null ? req.title() : incident.getTitle(),
                    req.description() != null ? req.description() : incident.getDescription()
            );
        }
        if (req.priority() != null) {
            try {
                com.mannschaft.app.incident.IncidentPriority.valueOf(req.priority());
            } catch (IllegalArgumentException e) {
                throw new BusinessException(IncidentErrorCode.INCIDENT_004);
            }
            incident.changePriority(req.priority());
        }

        IncidentEntity saved = incidentRepository.save(incident);
        log.info("インシデント更新: id={}, userId={}", id, userId);
        return toResponse(saved, userId);
    }

    /**
     * インシデントのステータスを変更する。
     * IncidentStatusHistoryEntityを保存し、IncidentStatusChangedEventを発行する。
     *
     * <p>可否は {@link IncidentTransitionPolicy} の遷移表で決まる。判定の順序は次のとおり。</p>
     * <ol>
     *   <li>不在・entity 由来 scope に非所属: 存在秘匿のため 404（INCIDENT_002）</li>
     *   <li>管理者・担当者・報告者のいずれでもない（SUPPORTER を含む）: 403（COMMON_002）</li>
     *   <li>未知の値、または遷移表に無い遷移: 409（INCIDENT_004）</li>
     *   <li>遷移表にはあるが、操作者の役割では実行できない: 403（COMMON_002）</li>
     *   <li>REOPENED で理由（comment）が空白: 400（COMMON_001）</li>
     * </ol>
     *
     * @param id        インシデントID
     * @param changedBy 変更者ユーザーID
     * @param newStatus 新ステータス文字列
     * @param comment   変更コメント（任意。空白だけなら null として保存する）
     * @return 更新後インシデントレスポンス
     */
    @Transactional
    public IncidentResponse changeStatus(Long id, Long changedBy, String newStatus, String comment) {
        IncidentEntity incident = findIncidentOrThrow(id);
        String oldStatus = incident.getStatus();
        String reason = comment == null || comment.isBlank() ? null : comment;
        checkTransition(incident, newStatus, reason, requireActorOrConceal(incident, changedBy));

        // ステータス変更
        incident.changeStatus(newStatus);
        IncidentEntity saved = incidentRepository.save(incident);

        // ステータス履歴を保存
        IncidentStatusHistoryEntity history = IncidentStatusHistoryEntity.builder()
                .incidentId(id)
                .fromStatus(oldStatus)
                .toStatus(newStatus)
                .changedBy(changedBy)
                .comment(reason)
                .build();
        statusHistoryRepository.save(history);

        log.info("インシデントステータス変更: id={}, {} -> {}, changedBy={}",
                id, oldStatus, newStatus, changedBy);

        // IncidentStatusChangedEvent発行
        eventPublisher.publish(new IncidentStatusChangedEvent(
                saved.getId(),
                saved.getScopeType(),
                saved.getScopeId(),
                oldStatus,
                newStatus,
                changedBy,
                reason
        ));

        return toResponse(saved, changedBy);
    }

    /**
     * インシデントに担当者をアサインする。
     * IncidentAssignmentEntityを保存し、IncidentAssignedEventを発行する。
     *
     * <p>認可: ADMIN相当。entity 由来 scope に非所属なら存在秘匿のため 404、
     * 所属しているが ADMIN でない場合は 403。</p>
     *
     * <p>EXTERNAL（外部業者）は、業者名を受け取る項目がリクエストに無く、名前の無い壊れた行になるため、対応するまで
     * 400 で拒否する。担当者になれるのは、そのスコープのインシデントを見られる正式な在籍者
     * （{@link ScopeContentAccessGate#isActiveRegularMember}。候補一覧と同じ条件）だけで、それ以外は不在の ID と同じ
     * 404（INCIDENT_008）にする。既に担当なら 409（INCIDENT_011）。</p>
     *
     * @param id           インシデントID
     * @param assigneeId   担当者ID
     * @param assigneeType 担当者種別（USER のみ）
     * @param userId       操作者ユーザーID
     * @return 更新後インシデントレスポンス
     */
    @Transactional
    public IncidentResponse assignIncident(Long id, Long assigneeId, String assigneeType, Long userId) {
        // 同時割当で同じ担当者が 2 行にならないよう、二重割当の確認から保存までをインシデントの行ロックで直列化する。
        // 先に普通の読み取りをすると、ロック待ちの間に確定した割当がスナップショットに見えないため、必ず最初に取る。
        IncidentEntity incident = incidentRepository.findByIdForUpdate(id)
                .orElseThrow(() -> new BusinessException(IncidentErrorCode.INCIDENT_002));
        requireMemberOrConceal(incident, userId);
        accessControlService.checkAdminOrAbove(userId, incident.getScopeId(), incident.getScopeType());

        if (!AssigneeType.USER.name().equals(assigneeType)) {
            throw invalidInput("assigneeType", EnumInputParser.INVALID_ENUM_KEY, EnumInputParser.INVALID_ENUM_MESSAGE);
        }
        if (assigneeId == null) {
            throw invalidInput("assigneeId", "validation.field.required", "必須項目です");
        }
        if (!scopeContentAccessGate.isActiveRegularMember(
                assigneeId, incident.getScopeId(), incident.getScopeType())) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_008);
        }
        if (assignmentRepository.existsByIncidentIdAndUserIdAndAssigneeType(id, assigneeId, assigneeType)) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_011);
        }

        IncidentAssignmentEntity assignment = IncidentAssignmentEntity.builder()
                .incidentId(id)
                .assigneeType(assigneeType)
                .userId(assigneeId)
                .build();
        assignmentRepository.save(assignment);

        log.info("インシデント担当者アサイン: incidentId={}, assigneeId={}, type={}",
                id, assigneeId, assigneeType);
        eventPublisher.publish(new IncidentAssignedEvent(id, assigneeId, userId));
        return toResponse(incident, userId);
    }

    /**
     * インシデントを論理削除する。
     *
     * <p>認可: ADMIN相当。entity 由来 scope に非所属なら存在秘匿のため 404、
     * 所属しているが ADMIN でない場合は 403。</p>
     *
     * @param id     インシデントID
     * @param userId 操作者ユーザーID
     */
    @Transactional
    public void deleteIncident(Long id, Long userId) {
        IncidentEntity incident = findIncidentOrThrow(id);
        requireMemberOrConceal(incident, userId);
        accessControlService.checkAdminOrAbove(userId, incident.getScopeId(), incident.getScopeType());

        incident.softDelete();
        incidentRepository.save(incident);
        log.info("インシデント論理削除: id={}", id);
    }

    // ========================================
    // 内部メソッド
    // ========================================

    private static BusinessException invalidInput(String field, String messageKey, String jaMessage) {
        return new BusinessException(CommonErrorCode.COMMON_001,
                List.of(ErrorResponse.FieldError.ofKey(field, messageKey, jaMessage)));
    }

    /**
     * IDでインシデントを取得する。見つからない場合は INCIDENT_002 例外をスロー。
     */
    public IncidentEntity findIncidentOrThrow(Long id) {
        return incidentRepository.findByIdAndDeletedAtIsNull(id)
                .orElseThrow(() -> new BusinessException(IncidentErrorCode.INCIDENT_002));
    }

    /** 状態変更の可否を {@link #changeStatus} の Javadoc に書いた順序で判定する。 */
    private void checkTransition(IncidentEntity incident, String newStatus, String reason, IncidentActor actor) {
        if (actor.transitionRoles().isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        IncidentStatus from = IncidentStatus.parse(incident.getStatus())
                .orElseThrow(() -> new BusinessException(IncidentErrorCode.INCIDENT_004));
        IncidentStatus to = IncidentStatus.parse(newStatus)
                .orElseThrow(() -> new BusinessException(IncidentErrorCode.INCIDENT_004));
        if (!IncidentTransitionPolicy.isDefined(from, to)) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_004);
        }
        if (!IncidentTransitionPolicy.isPermitted(from, to, actor.transitionRoles())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        if (to == IncidentStatus.REOPENED && reason == null) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
    }

    /** 呼び出した人の立場に応じた {@code allowedTransitions} / {@code canEdit} を付けて応答に変換する。 */
    private IncidentResponse toResponse(IncidentEntity incident, Long userId) {
        return IncidentResponse.from(incident, incidentAccessGuard.resolveActor(incident, userId));
    }

    /** 操作者の立場を解決する。entity 由来 scope に非所属なら存在秘匿のため 404。 */
    private IncidentActor requireActorOrConceal(IncidentEntity incident, Long userId) {
        IncidentActor actor = incidentAccessGuard.resolveActor(incident, userId);
        if (!actor.belongs()) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_002);
        }
        return actor;
    }

    /**
     * 認可根治戦役 Wave3-B3 BOLA是正: ID 直指定 EP で使う共通ガード。
     * URL に scope が現れないため、entity を先に fetch した上で呼び出しユーザーが
     * entity 由来 scope のメンバーであることを検証する。非メンバーは越境 ID の存在を秘匿するため、
     * 通常の {@code checkMembership}（403）ではなく entity の NOT_FOUND コード（404）を投げる。
     */
    private void requireMemberOrConceal(IncidentEntity incident, Long userId) {
        // 変更系もインシデント本文（IncidentResponse）を返すため、親チーム上限を含む読み取りの門で判定する。
        if (!scopeContentAccessGate.canAccessScopeContent(userId, incident.getScopeId(), incident.getScopeType())) {
            throw new BusinessException(IncidentErrorCode.INCIDENT_002);
        }
    }
}
