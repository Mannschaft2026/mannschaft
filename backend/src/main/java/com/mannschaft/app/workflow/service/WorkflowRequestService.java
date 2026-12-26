package com.mannschaft.app.workflow.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.UuidV7;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.workflow.WorkflowErrorCode;
import com.mannschaft.app.workflow.WorkflowScopes;
import com.mannschaft.app.workflow.WorkflowStatus;
import com.mannschaft.app.workflow.dto.CreateWorkflowRequestRequest;
import com.mannschaft.app.workflow.dto.UpdateWorkflowRequestRequest;
import com.mannschaft.app.workflow.dto.WorkflowRequestResponse;
import com.mannschaft.app.workflow.entity.WorkflowRequestApproverEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestStepEntity;
import com.mannschaft.app.workflow.entity.WorkflowTemplateEntity;
import com.mannschaft.app.workflow.entity.WorkflowTemplateStepEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestApproverRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestAttachmentRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestSourceLockRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestStepRepository;
import com.mannschaft.app.workflow.repository.WorkflowTemplateStepRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * ワークフロー申請サービス。申請のCRUD・提出・取り下げ・ステータス管理を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WorkflowRequestService {

    private final WorkflowRequestRepository requestRepository;
    private final WorkflowRequestStepRepository requestStepRepository;
    private final WorkflowRequestApproverRepository approverRepository;
    private final WorkflowRequestAttachmentRepository attachmentRepository;
    private final StorageAclService storageAclService;
    private final WorkflowTemplateStepRepository templateStepRepository;
    /** 連携元ロック行（CMP-260909-2152 β2 {@link #startOrResumeForSource}）。 */
    private final WorkflowRequestSourceLockRepository sourceLockRepository;
    private final WorkflowTemplateService templateService;
    private final WorkflowRequestResponseAssembler responseAssembler;
    private final WorkflowApproverEligibility approverEligibility;
    private final AccessControlService accessControlService;
    /** 親チーム公開範囲（MEMBERS_AND_ABOVE）を中身の閲覧上限にする共通の門（CMP-261124-0159 PR-W8）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * スコープ内の申請一覧をページング取得する。
     *
     * <p>認可: スコープメンバーのみ（Wave 2 トランシェ2C。非メンバーは 403）。
     * 指定承認者は非 ADMIN メンバーでもあり得るため、メンバー可視とする。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param actorUserId 操作者ユーザーID
     * @param status      ステータスフィルタ（null の場合は全件）
     * @param pageable    ページング情報
     * @return 申請レスポンスのページ
     */
    public Page<WorkflowRequestResponse> listRequests(String scopeType, Long scopeId, Long actorUserId,
                                                      String status, Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, scopeId, WorkflowScopes.canonical(scopeType));
        Page<WorkflowRequestEntity> page;
        if (status != null) {
            WorkflowStatus workflowStatus = EnumInputParser.parse(WorkflowStatus.class, status, "status");
            page = requestRepository.findByScopeTypeAndScopeIdAndStatusOrderByCreatedAtDesc(
                    scopeType, scopeId, workflowStatus, pageable);
        } else {
            page = requestRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDesc(scopeType, scopeId, pageable);
        }
        return assemblePage(page);
    }

    /**
     * 自分の申請一覧を組織横断的にページング取得する。
     *
     * <p>F05.6 Phase 11 第二陣（2-γ）で追加。MEMBER ロールがフロントエンドの「マイ申請ページ」で
     * 自分の申請をスコープを跨いで一覧表示するためのエンドポイントを支える。</p>
     *
     * @param currentUserId 操作者ユーザー ID
     * @param status        ステータスフィルタ（null の場合は全件）
     * @param pageable      ページング情報
     * @return 申請レスポンスのページ
     */
    public Page<WorkflowRequestResponse> listMyRequests(Long currentUserId, String status, Pageable pageable) {
        // 申請の入力値・承認者情報はチームの中身。申請者本人でも、親チーム上限（非公開チームの正式メンバー以上）を越える
        // チームの申請は返さない。母集団（チーム ID）を 1 本で引き、上限判定は一括（チーム数・件数に比例しない）で、
        // ページング・総件数の前に除外する（CMP-261124-0159 PR-W8）。
        List<Long> teamIds = requestRepository.findTeamScopeIdsByRequestedBy(currentUserId);
        java.util.Set<Long> excluded = new java.util.LinkedHashSet<>(
                scopeContentAccessGate.findTeamIdsBeyondContentCap(currentUserId, teamIds));
        if (excluded.isEmpty()) {
            excluded.add(-1L); // IN 句に空集合を渡せないための番兵（存在しないチーム ID）
        }
        Page<WorkflowRequestEntity> page;
        if (status != null) {
            WorkflowStatus workflowStatus = EnumInputParser.parse(WorkflowStatus.class, status, "status");
            page = requestRepository.findMineByStatusExcludingTeams(currentUserId, workflowStatus, excluded, pageable);
        } else {
            page = requestRepository.findMineExcludingTeams(currentUserId, excluded, pageable);
        }
        return assemblePage(page);
    }

    /**
     * 申請詳細を取得する。
     *
     * <p>認可: 申請者本人、または entity 由来スコープのメンバー/ADMIN のみ。
     * それ以外は 404 で存在秘匿（BOLA対策・Wave 2 トランシェ2C）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param requestId   申請ID
     * @param actorUserId 操作者ユーザーID
     * @return 申請レスポンス
     */
    public WorkflowRequestResponse getRequest(String scopeType, Long scopeId, Long requestId, Long actorUserId) {
        WorkflowRequestEntity entity = findRequestOrThrow(scopeType, scopeId, requestId);
        checkRequestVisibility(entity, actorUserId);
        return responseAssembler.assemble(entity);
    }

    /**
     * 申請を作成する（下書き状態）— API 公開入口（Wave 2 トランシェ2C）。
     *
     * <p>認可: スコープメンバーのみ（非メンバーは 403）。認可後に {@link #createRequest} へ委譲する。
     * バッチ（シフト予算 100% 到達の自動起動）は操作ユーザーが存在しないため、
     * 認可ゲートを持たない {@link #createRequest} を直接呼ぶ
     * （認可ガードは public 入口に置き、共有メソッドをバッチの巻き添えにしない）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param actorUserId 申請者（操作者）ユーザーID
     * @param request     作成リクエスト
     * @return 作成された申請レスポンス
     */
    @Transactional
    public WorkflowRequestResponse createRequestAsUser(String scopeType, Long scopeId, Long actorUserId,
                                                       CreateWorkflowRequestRequest request) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, scopeId, WorkflowScopes.canonical(scopeType));
        WorkflowFieldValues.requireValidJson(request.getFieldValues());
        return createRequest(scopeType, scopeId, actorUserId, request);
    }

    /**
     * 申請を作成する（下書き状態）— 内部共有入口（バッチ・システム起動用）。
     *
     * <p>テンプレートはスコープ整合を検証する: 指定された templateId が path のスコープに
     * 属さない場合は 404（TEMPLATE_NOT_FOUND）で存在秘匿する（クロススコープのテンプレート
     * 探索・流用の根治。Wave 2 トランシェ2C）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param userId    申請者ユーザーID（システム自動起動時は null）
     * @param request   作成リクエスト
     * @return 作成された申請レスポンス
     */
    @Transactional
    public WorkflowRequestResponse createRequest(String scopeType, Long scopeId, Long userId,
                                                  CreateWorkflowRequestRequest request) {
        WorkflowTemplateEntity template = templateService.getTemplateEntity(request.getTemplateId());

        if (!WorkflowScopes.canonical(template.getScopeType()).equals(WorkflowScopes.canonical(scopeType))
                || !template.getScopeId().equals(scopeId)) {
            throw new BusinessException(WorkflowErrorCode.TEMPLATE_NOT_FOUND);
        }

        if (!template.getIsActive()) {
            throw new BusinessException(WorkflowErrorCode.TEMPLATE_INACTIVE);
        }

        WorkflowRequestEntity entity = WorkflowRequestEntity.builder()
                .templateId(request.getTemplateId())
                .scopeType(scopeType)
                .scopeId(scopeId)
                .title(request.getTitle())
                .requestedBy(userId)
                .fieldValues(request.getFieldValues())
                .sourceType(request.getSourceType())
                .sourceId(request.getSourceId())
                .build();

        WorkflowRequestEntity saved = requestRepository.save(entity);

        log.info("ワークフロー申請作成: scopeType={}, scopeId={}, requestId={}", scopeType, scopeId, saved.getId());
        return responseAssembler.assemble(saved);
    }

    /**
     * 申請を更新する（下書き状態のみ）。
     *
     * <p>認可: 申請者本人、または entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ（403）。
     * パスと不一致の requestId は 404 で存在秘匿（BOLA対策）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param requestId   申請ID
     * @param actorUserId 操作者ユーザーID
     * @param request     更新リクエスト
     * @return 更新された申請レスポンス
     */
    @Transactional
    public WorkflowRequestResponse updateRequest(String scopeType, Long scopeId, Long requestId,
                                                  Long actorUserId, UpdateWorkflowRequestRequest request) {
        WorkflowRequestEntity entity = findRequestOrThrow(scopeType, scopeId, requestId);
        checkContentCap(actorUserId, entity);
        checkOwnerOrAdminOnEntityScope(actorUserId, entity);

        if (entity.getStatus() != WorkflowStatus.DRAFT) {
            throw new BusinessException(WorkflowErrorCode.INVALID_STATUS_TRANSITION);
        }

        WorkflowFieldValues.requireValidJson(request.getFieldValues());

        entity.updateTitle(request.getTitle());
        entity.updateFieldValues(request.getFieldValues());

        WorkflowRequestEntity saved = requestRepository.save(entity);
        log.info("ワークフロー申請更新: requestId={}", requestId);
        return responseAssembler.assemble(saved);
    }

    /**
     * 申請を提出する — API 公開入口（Wave 2 トランシェ2C）。
     *
     * <p>認可: 申請者本人、または entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ（403）。
     * パスと不一致の requestId は 404 で存在秘匿（BOLA対策）。認可後に
     * {@link #submitRequest} へ委譲する。バッチ（シフト予算 100% 到達の自動起動）は
     * 認可ゲートを持たない {@link #submitRequest} を直接呼ぶ。</p>
     *
     * <p>最後まで承認できない申請を作らないため、テンプレートのステップと承認者を提出の前に検査し、満たさなければ
     * 状態を変えずに 409 で拒む（{@link #checkApprovableSteps}。CMP-261226-0021）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param requestId   申請ID
     * @param actorUserId 操作者ユーザーID
     * @return 更新された申請レスポンス
     */
    @Transactional
    public WorkflowRequestResponse submitRequestAsUser(String scopeType, Long scopeId, Long requestId,
                                                       Long actorUserId) {
        WorkflowRequestEntity entity = findRequestOrThrow(scopeType, scopeId, requestId);
        checkContentCap(actorUserId, entity);
        checkOwnerOrAdminOnEntityScope(actorUserId, entity);
        if (!entity.isSubmittable()) {
            throw new BusinessException(WorkflowErrorCode.INVALID_STATUS_TRANSITION);
        }
        checkApprovableSteps(entity);
        return submitRequest(scopeType, scopeId, requestId);
    }

    /**
     * 申請を提出する — 内部共有入口（バッチ・システム起動用）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param requestId 申請ID
     * @return 更新された申請レスポンス
     */
    @Transactional
    public WorkflowRequestResponse submitRequest(String scopeType, Long scopeId, Long requestId) {
        WorkflowRequestEntity entity = findRequestOrThrow(scopeType, scopeId, requestId);

        if (!entity.isSubmittable()) {
            throw new BusinessException(WorkflowErrorCode.INVALID_STATUS_TRANSITION);
        }

        entity.submit();

        List<WorkflowTemplateStepEntity> templateSteps =
                templateStepRepository.findByTemplateIdOrderByStepOrderAsc(entity.getTemplateId());

        for (WorkflowTemplateStepEntity templateStep : templateSteps) {
            WorkflowRequestStepEntity requestStep = WorkflowRequestStepEntity.builder()
                    .requestId(entity.getId())
                    .stepOrder(templateStep.getStepOrder())
                    .approvalType(templateStep.getApprovalType())
                    .build();
            WorkflowRequestStepEntity savedStep = requestStepRepository.save(requestStep);

            if (templateStep.getApproverUserIds() != null) {
                createApproversFromJson(savedStep.getId(), templateStep.getApproverUserIds());
            }
        }

        if (!templateSteps.isEmpty()) {
            entity.startProgress();
            WorkflowRequestStepEntity firstStep =
                    requestStepRepository.findByRequestIdAndStepOrder(entity.getId(), 1)
                            .orElseThrow(() -> new BusinessException(WorkflowErrorCode.STEP_NOT_FOUND));
            firstStep.startProgress();
            requestStepRepository.save(firstStep);
        }

        WorkflowRequestEntity saved = requestRepository.save(entity);
        log.info("ワークフロー申請提出: requestId={}", requestId);
        return responseAssembler.assemble(saved);
    }

    /**
     * CMP-260909-2152 β2: 連携元（source_type, source_id）単位で申請を 1 件に保ちつつ起票・提出再開する（システム起動用。認可なし）。
     *
     * <p>独立した 1TX（呼び出し元の TX・コミット後処理に参加しない）・workflow Repository のみ。</p>
     * <ol>
     *   <li>連携元ロック行（UNIQUE(source_type, source_id)）を作成（既存なら同じ行）し FOR UPDATE で握る。
     *       同じ連携元の呼び出しはここで直列化される</li>
     *   <li>同じ連携元の生存申請（論理削除を除く）のうち、スコープ・雛形が一致し申請者が無い（システム起票）ものを古い順に取り、
     *       最古を正とする（2 件以上は既存重複として警告ログ。触らない）。一般の申請作成 API でも連携元を指定できるため、
     *       他組織や利用者が作った申請は採用しない</li>
     *   <li>無ければ作成と提出を同じ TX で行う（提出で落ちれば作成ごと巻き戻り、下書きを残さない）</li>
     *   <li>正の申請が DRAFT なら提出を再開する</li>
     *   <li>提出済み以降なら何もしない</li>
     * </ol>
     * <p>既存の申請データに一意制約は付けない（既存重複の恐れ）。重複排除はロック行で行う。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープ ID
     * @param templateId  ワークフロー雛形 ID
     * @param sourceType  連携元種別
     * @param sourceId    連携元 ID
     * @param title       起票時のタイトル
     * @param fieldValues 起票時の入力値（JSON、null 可）
     * @return 正とした申請
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WorkflowRequestResponse startOrResumeForSource(String scopeType, Long scopeId, Long templateId,
                                                          String sourceType, Long sourceId,
                                                          String title, String fieldValues) {
        sourceLockRepository.insertOrTouch(toBytes(UuidV7.generate()), sourceType, sourceId);
        sourceLockRepository.lockBySource(sourceType, sourceId);

        List<WorkflowRequestEntity> live = requestRepository
                .findBySourceTypeAndSourceIdAndScopeTypeAndScopeIdAndTemplateIdAndRequestedByIsNullOrderByIdAsc(
                        sourceType, sourceId, scopeType, scopeId, templateId);
        if (live.isEmpty()) {
            WorkflowRequestResponse created = createRequest(scopeType, scopeId, null,
                    new CreateWorkflowRequestRequest(templateId, title, fieldValues, sourceType, sourceId));
            return submitRequest(scopeType, scopeId, created.getId());
        }
        if (live.size() > 1) {
            log.warn("ワークフロー申請: 同じ連携元の生存申請が複数あるため最古を正とする: sourceType={}, sourceId={}, requestIds={}",
                    sourceType, sourceId, live.stream().map(WorkflowRequestEntity::getId).toList());
        }
        WorkflowRequestEntity head = live.get(0);
        if (head.isSubmittable()) {
            return submitRequest(scopeType, scopeId, head.getId());
        }
        return responseAssembler.assemble(head);
    }

    /**
     * 連携元に結び付き済みの申請を読み、下書きなら提出を再開する（システム起動用。認可なし）。
     * 論理削除されていれば空を返し、作り直さない。
     *
     * @return 生きている申請。無ければ空
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<WorkflowRequestResponse> resumeLinkedRequest(String scopeType, Long scopeId, String sourceType,
                                                                 Long sourceId, Long requestId) {
        sourceLockRepository.insertOrTouch(toBytes(UuidV7.generate()), sourceType, sourceId);
        sourceLockRepository.lockBySource(sourceType, sourceId);
        return requestRepository.findByIdAndScopeTypeAndScopeId(requestId, scopeType, scopeId)
                .map(request -> request.isSubmittable()
                        ? submitRequest(scopeType, scopeId, request.getId())
                        : responseAssembler.assemble(request));
    }

    /** UUID → BINARY(16)（Hibernate が UUID を書くのと同じ並び）。ネイティブ SQL の主キー受け渡し用。 */
    private static byte[] toBytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    /**
     * 申請を取り下げる。
     *
     * <p>認可: 申請者本人、または entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ（403）。
     * パスと不一致の requestId は 404 で存在秘匿（BOLA対策）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param requestId   申請ID
     * @param actorUserId 操作者ユーザーID
     * @return 更新された申請レスポンス
     */
    @Transactional
    public WorkflowRequestResponse withdrawRequest(String scopeType, Long scopeId, Long requestId,
                                                   Long actorUserId) {
        WorkflowRequestEntity entity = findRequestOrThrow(scopeType, scopeId, requestId);
        checkContentCap(actorUserId, entity);
        checkOwnerOrAdminOnEntityScope(actorUserId, entity);

        if (!entity.isWithdrawable()) {
            throw new BusinessException(WorkflowErrorCode.INVALID_STATUS_TRANSITION);
        }

        entity.withdraw();
        WorkflowRequestEntity saved = requestRepository.save(entity);
        log.info("ワークフロー申請取り下げ: requestId={}", requestId);
        return responseAssembler.assemble(saved);
    }

    /**
     * 申請を論理削除する。
     *
     * <p>認可: 申請者本人、または entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ（403）。
     * パスと不一致の requestId は 404 で存在秘匿（BOLA対策）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param requestId   申請ID
     * @param actorUserId 操作者ユーザーID
     */
    @Transactional
    public void deleteRequest(String scopeType, Long scopeId, Long requestId, Long actorUserId) {
        WorkflowRequestEntity entity = findRequestOrThrow(scopeType, scopeId, requestId);
        checkOwnerOrAdminOnEntityScope(actorUserId, entity);
        attachmentRepository.findByRequestIdOrderByCreatedAtAsc(requestId).forEach(attachment ->
                storageAclService.releaseClaimed(attachment.getFileKey(),
                        new StorageAclAttachmentBinding("WORKFLOW_REQUEST_ATTACHMENT", attachment.getId().toString())));
        entity.softDelete();
        requestRepository.save(entity);
        log.info("ワークフロー申請削除: requestId={}", requestId);
    }

    /**
     * 申請エンティティを取得する（他サービスから利用）。
     *
     * @param requestId 申請ID
     * @return 申請エンティティ
     */
    public WorkflowRequestEntity getRequestEntity(Long requestId) {
        return requestRepository.findById(requestId)
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.REQUEST_NOT_FOUND));
    }

    /**
     * 申請の可視性を検証する（★BOLA厳禁★・Wave 2 トランシェ2C）。
     *
     * <p>申請者本人・entity 由来スコープのメンバー・ADMIN のいずれでもない場合は
     * 404（REQUEST_NOT_FOUND）で存在秘匿する。ADMIN 判定は user_roles 系統のため、
     * memberships 系統の isMember と両方を見る。</p>
     */
    private void checkRequestVisibility(WorkflowRequestEntity entity, Long actorUserId) {
        String canonicalScope = WorkflowScopes.canonical(entity.getScopeType());
        if (scopeContentAccessGate.canAccessScopeContent(actorUserId, entity.getScopeId(), canonicalScope)) {
            return;
        }
        // 申請者本人・ADMIN の「高速パス」にも親チーム上限を AND する（在籍を失い user_roles に ADMIN だけ残った人や、
        // 退会後の申請者に、非公開チームの申請を読ませない。CMP-261124-0159 PR-W8）。
        boolean requester = actorUserId != null && actorUserId.equals(entity.getRequestedBy());
        if ((requester || scopeContentAccessGate.isScopeAdminOrAbove(actorUserId, entity.getScopeId(), canonicalScope))
                && !scopeContentAccessGate.isBeyondTeamContentCap(actorUserId, entity.getScopeId(), canonicalScope)) {
            return;
        }
        throw new BusinessException(WorkflowErrorCode.REQUEST_NOT_FOUND);
    }

    /**
     * 変更後の申請詳細を返す書き込みの入口で、親チーム上限を越える利用者を状態変更の前に拒否する
     * （申請者本人・ADMIN の高速パスにも掛ける）。拒否は非所属者の書き込みと同一の 403（COMMON_002）。
     */
    private void checkContentCap(Long actorUserId, WorkflowRequestEntity entity) {
        if (scopeContentAccessGate.isBeyondTeamContentCap(actorUserId, entity.getScopeId(),
                WorkflowScopes.canonical(entity.getScopeType()))) {
            throw new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 申請者本人、または entity 由来スコープの ADMIN/DEPUTY_ADMIN であることを検証する（★BOLA厳禁★）。
     *
     * <p>path で渡された scopeId をそのまま信用せず、取得済み entity の scopeType/scopeId で
     * 認可する。違反時は 403（COMMON_002）。</p>
     */
    private void checkOwnerOrAdminOnEntityScope(Long actorUserId, WorkflowRequestEntity entity) {
        accessControlService.checkOwnerOrAdmin(
                actorUserId, entity.getRequestedBy(),
                entity.getScopeId(), WorkflowScopes.canonical(entity.getScopeType()));
    }

    /**
     * 申請を取得する。存在しない場合は例外をスローする。
     */
    private WorkflowRequestEntity findRequestOrThrow(String scopeType, Long scopeId, Long requestId) {
        return requestRepository.findByIdAndScopeTypeAndScopeId(requestId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.REQUEST_NOT_FOUND));
    }

    /** ページの全件の応答を、件数に依らない本数の照会で組み立てる。 */
    private Page<WorkflowRequestResponse> assemblePage(Page<WorkflowRequestEntity> page) {
        return new PageImpl<>(responseAssembler.assembleAll(page.getContent()),
                page.getPageable(), page.getTotalElements());
    }

    /**
     * テンプレートのステップが提出できる状態かを検査する（画面からの提出だけ。システム起動の入口には掛けない）。
     *
     * <ul>
     *   <li>ステップが無い、または順序が 1 からの連番でない → {@code TEMPLATE_STEPS_NOT_READY}</li>
     *   <li>承認者の居ないステップ・読めない指定・重複、または今は承認できない承認者（離脱・退会・凍結など）を含む
     *       → {@code APPROVER_UNAVAILABLE}（誰が該当するかは返さない）</li>
     * </ul>
     */
    private void checkApprovableSteps(WorkflowRequestEntity entity) {
        List<WorkflowTemplateStepEntity> steps =
                templateStepRepository.findByTemplateIdOrderByStepOrderAsc(entity.getTemplateId());
        boolean sequential = IntStream.range(0, steps.size())
                .allMatch(i -> steps.get(i).getStepOrder() == i + 1);
        if (steps.isEmpty() || !sequential) {
            throw new BusinessException(WorkflowErrorCode.TEMPLATE_STEPS_NOT_READY);
        }
        Set<Long> approverIds = new HashSet<>();
        for (WorkflowTemplateStepEntity step : steps) {
            List<Long> stepApproverIds = WorkflowApproverEligibility.parseUserIds(step.getApproverUserIds());
            if (stepApproverIds.isEmpty() || new HashSet<>(stepApproverIds).size() != stepApproverIds.size()) {
                throw new BusinessException(WorkflowErrorCode.APPROVER_UNAVAILABLE);
            }
            approverIds.addAll(stepApproverIds);
        }
        if (!approverEligibility.filterEligible(entity.getScopeType(), entity.getScopeId(), approverIds)
                .containsAll(approverIds)) {
            throw new BusinessException(WorkflowErrorCode.APPROVER_UNAVAILABLE);
        }
    }

    /**
     * JSON形式の承認者ユーザーIDリストから承認者レコードを作成する。
     */
    private void createApproversFromJson(Long requestStepId, String approverUserIdsJson) {
        String cleaned = approverUserIdsJson.replaceAll("[\\[\\]\\s]", "");
        if (cleaned.isEmpty()) {
            return;
        }
        String[] ids = cleaned.split(",");
        for (String idStr : ids) {
            Long userId = Long.parseLong(idStr.trim());
            WorkflowRequestApproverEntity approver = WorkflowRequestApproverEntity.builder()
                    .requestStepId(requestStepId)
                    .approverUserId(userId)
                    .build();
            approverRepository.save(approver);
        }
    }
}
