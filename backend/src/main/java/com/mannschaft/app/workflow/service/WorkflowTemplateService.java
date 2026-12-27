package com.mannschaft.app.workflow.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.workflow.ApprovalType;
import com.mannschaft.app.workflow.ApproverType;
import com.mannschaft.app.workflow.WorkflowErrorCode;
import com.mannschaft.app.workflow.WorkflowFieldType;
import com.mannschaft.app.workflow.WorkflowMapper;
import com.mannschaft.app.workflow.WorkflowScopes;
import com.mannschaft.app.workflow.dto.CreateWorkflowTemplateRequest;
import com.mannschaft.app.workflow.dto.TemplateFieldRequest;
import com.mannschaft.app.workflow.dto.TemplateStepRequest;
import com.mannschaft.app.workflow.dto.UpdateWorkflowTemplateRequest;
import com.mannschaft.app.workflow.dto.WorkflowTemplateResponse;
import com.mannschaft.app.workflow.entity.WorkflowTemplateEntity;
import com.mannschaft.app.workflow.entity.WorkflowTemplateFieldEntity;
import com.mannschaft.app.workflow.entity.WorkflowTemplateStepEntity;
import com.mannschaft.app.workflow.repository.WorkflowTemplateFieldRepository;
import com.mannschaft.app.workflow.repository.WorkflowTemplateRepository;
import com.mannschaft.app.workflow.repository.WorkflowTemplateStepRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * ワークフローテンプレートサービス。テンプレートのCRUD・有効化/無効化を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WorkflowTemplateService {

    private final WorkflowTemplateRepository templateRepository;
    private final WorkflowTemplateStepRepository stepRepository;
    private final WorkflowTemplateFieldRepository fieldRepository;
    private final WorkflowMapper workflowMapper;
    private final AccessControlService accessControlService;
    /** 親チーム公開範囲（MEMBERS_AND_ABOVE）を中身の閲覧上限にする共通の門（CMP-261124-0159 PR-W8）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final WorkflowApproverEligibility approverEligibility;

    /**
     * スコープ内のテンプレート一覧をページング取得する。
     *
     * <p>認可: スコープメンバーのみ（Wave 2 トランシェ2C。非メンバーは 403）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param actorUserId 操作者ユーザーID
     * @param pageable    ページング情報
     * @return テンプレートレスポンスのページ
     */
    public Page<WorkflowTemplateResponse> listTemplates(String scopeType, Long scopeId, Long actorUserId,
                                                        Pageable pageable) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, scopeId, WorkflowScopes.canonical(scopeType));
        return templateRepository.findByScopeTypeAndScopeIdOrderBySortOrderAsc(scopeType, scopeId, pageable)
                .map(entity -> {
                    List<WorkflowTemplateStepEntity> steps = stepRepository.findByTemplateIdOrderByStepOrderAsc(entity.getId());
                    List<WorkflowTemplateFieldEntity> fields = fieldRepository.findByTemplateIdOrderBySortOrderAsc(entity.getId());
                    return workflowMapper.toTemplateDetailResponse(entity, steps, fields);
                });
    }

    /**
     * スコープ内の有効なテンプレート一覧を取得する。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 有効なテンプレートレスポンスリスト
     */
    public List<WorkflowTemplateResponse> listActiveTemplates(String scopeType, Long scopeId) {
        return templateRepository.findByScopeTypeAndScopeIdAndIsActiveTrueOrderBySortOrderAsc(scopeType, scopeId)
                .stream()
                .map(entity -> {
                    List<WorkflowTemplateStepEntity> steps = stepRepository.findByTemplateIdOrderByStepOrderAsc(entity.getId());
                    List<WorkflowTemplateFieldEntity> fields = fieldRepository.findByTemplateIdOrderBySortOrderAsc(entity.getId());
                    return workflowMapper.toTemplateDetailResponse(entity, steps, fields);
                })
                .toList();
    }

    /**
     * テンプレート詳細を取得する。
     *
     * <p>認可: スコープメンバーのみ（403）。パスと不一致の templateId は 404 で存在秘匿（BOLA対策）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param templateId  テンプレートID
     * @param actorUserId 操作者ユーザーID
     * @return テンプレートレスポンス
     */
    public WorkflowTemplateResponse getTemplate(String scopeType, Long scopeId, Long templateId, Long actorUserId) {
        scopeContentAccessGate.checkScopeContentAccess(actorUserId, scopeId, WorkflowScopes.canonical(scopeType));
        WorkflowTemplateEntity entity = findTemplateOrThrow(scopeType, scopeId, templateId);
        List<WorkflowTemplateStepEntity> steps = stepRepository.findByTemplateIdOrderByStepOrderAsc(templateId);
        List<WorkflowTemplateFieldEntity> fields = fieldRepository.findByTemplateIdOrderBySortOrderAsc(templateId);
        return workflowMapper.toTemplateDetailResponse(entity, steps, fields);
    }

    /**
     * テンプレートを作成する。
     *
     * <p>認可: スコープの ADMIN/DEPUTY_ADMIN のみ（非ADMINは 403）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param userId    作成者ユーザーID
     * @param request   作成リクエスト
     * @return 作成されたテンプレートレスポンス
     */
    @Transactional
    public WorkflowTemplateResponse createTemplate(String scopeType, Long scopeId, Long userId,
                                                    CreateWorkflowTemplateRequest request) {
        accessControlService.checkAdminOrAbove(userId, scopeId, WorkflowScopes.canonical(scopeType));
        validateSteps(scopeType, scopeId, request.getSteps());
        WorkflowTemplateEntity entity = WorkflowTemplateEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .name(request.getName())
                .description(request.getDescription())
                .icon(request.getIcon())
                .color(request.getColor())
                .isSealRequired(request.getIsSealRequired())
                .sortOrder(request.getSortOrder() != null ? request.getSortOrder() : 0)
                .createdBy(userId)
                .build();

        WorkflowTemplateEntity saved = templateRepository.save(entity);

        List<WorkflowTemplateStepEntity> steps = saveSteps(saved.getId(), request.getSteps());
        List<WorkflowTemplateFieldEntity> fields = saveFields(saved.getId(), request.getFields());

        log.info("ワークフローテンプレート作成: scopeType={}, scopeId={}, templateId={}", scopeType, scopeId, saved.getId());
        return workflowMapper.toTemplateDetailResponse(saved, steps, fields);
    }

    /**
     * テンプレートを更新する。
     *
     * <p>認可: entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ（403）。
     * パスと不一致の templateId は 404 で存在秘匿（BOLA対策）。</p>
     *
     * <p>{@code request.version} が現在の値と食い違えば 409（{@code OPTIMISTIC_LOCK_CONFLICT}）で拒む。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param templateId  テンプレートID
     * @param actorUserId 操作者ユーザーID
     * @param request     更新リクエスト
     * @return 更新されたテンプレートレスポンス
     */
    @Transactional
    public WorkflowTemplateResponse updateTemplate(String scopeType, Long scopeId, Long templateId,
                                                    Long actorUserId, UpdateWorkflowTemplateRequest request) {
        WorkflowTemplateEntity entity = findTemplateOrThrow(scopeType, scopeId, templateId);
        checkAdminOnEntityScope(actorUserId, entity);
        if (!entity.getVersion().equals(request.getVersion())) {
            throw new BusinessException(WorkflowErrorCode.OPTIMISTIC_LOCK_CONFLICT);
        }
        validateSteps(entity.getScopeType(), entity.getScopeId(), request.getSteps());

        entity.update(
                request.getName(),
                request.getDescription(),
                request.getIcon(),
                request.getColor(),
                request.getIsSealRequired(),
                request.getSortOrder() != null ? request.getSortOrder() : 0);

        WorkflowTemplateEntity saved = templateRepository.save(entity);

        // 派生 delete は flush まで遅延し、IDENTITY の insert は即時に出る。古い行と新しい行が同じ順序・キーで
        // 並ばないよう、削除を先に確定してから入れる。
        stepRepository.deleteByTemplateId(templateId);
        stepRepository.flush();
        List<WorkflowTemplateStepEntity> steps = saveSteps(templateId, request.getSteps());
        List<WorkflowTemplateFieldEntity> fields = replaceFields(templateId, request.getFields());

        log.info("ワークフローテンプレート更新: templateId={}", templateId);
        return workflowMapper.toTemplateDetailResponse(saved, steps, fields);
    }

    /**
     * テンプレートを論理削除する。
     *
     * <p>認可: entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ（403）。
     * パスと不一致の templateId は 404 で存在秘匿（BOLA対策）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param templateId  テンプレートID
     * @param actorUserId 操作者ユーザーID
     */
    @Transactional
    public void deleteTemplate(String scopeType, Long scopeId, Long templateId, Long actorUserId) {
        WorkflowTemplateEntity entity = findTemplateOrThrow(scopeType, scopeId, templateId);
        checkAdminOnEntityScope(actorUserId, entity);
        entity.softDelete();
        templateRepository.save(entity);
        log.info("ワークフローテンプレート削除: templateId={}", templateId);
    }

    /**
     * テンプレートを有効化する。
     *
     * <p>認可: entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ（403）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param templateId  テンプレートID
     * @param actorUserId 操作者ユーザーID
     * @return 更新されたテンプレートレスポンス
     */
    @Transactional
    public WorkflowTemplateResponse activateTemplate(String scopeType, Long scopeId, Long templateId,
                                                     Long actorUserId) {
        WorkflowTemplateEntity entity = findTemplateOrThrow(scopeType, scopeId, templateId);
        checkAdminOnEntityScope(actorUserId, entity);
        entity.activate();
        // 応答の version を更新後の値にする（続けて編集したときに誤って競合にしない）
        WorkflowTemplateEntity saved = templateRepository.saveAndFlush(entity);
        List<WorkflowTemplateStepEntity> steps = stepRepository.findByTemplateIdOrderByStepOrderAsc(templateId);
        List<WorkflowTemplateFieldEntity> fields = fieldRepository.findByTemplateIdOrderBySortOrderAsc(templateId);
        log.info("ワークフローテンプレート有効化: templateId={}", templateId);
        return workflowMapper.toTemplateDetailResponse(saved, steps, fields);
    }

    /**
     * テンプレートを無効化する。
     *
     * <p>認可: entity 由来スコープの ADMIN/DEPUTY_ADMIN のみ（403）。</p>
     *
     * @param scopeType   スコープ種別
     * @param scopeId     スコープID
     * @param templateId  テンプレートID
     * @param actorUserId 操作者ユーザーID
     * @return 更新されたテンプレートレスポンス
     */
    @Transactional
    public WorkflowTemplateResponse deactivateTemplate(String scopeType, Long scopeId, Long templateId,
                                                       Long actorUserId) {
        WorkflowTemplateEntity entity = findTemplateOrThrow(scopeType, scopeId, templateId);
        checkAdminOnEntityScope(actorUserId, entity);
        entity.deactivate();
        // 応答の version を更新後の値にする（続けて編集したときに誤って競合にしない）
        WorkflowTemplateEntity saved = templateRepository.saveAndFlush(entity);
        List<WorkflowTemplateStepEntity> steps = stepRepository.findByTemplateIdOrderByStepOrderAsc(templateId);
        List<WorkflowTemplateFieldEntity> fields = fieldRepository.findByTemplateIdOrderBySortOrderAsc(templateId);
        log.info("ワークフローテンプレート無効化: templateId={}", templateId);
        return workflowMapper.toTemplateDetailResponse(saved, steps, fields);
    }

    /**
     * テンプレートエンティティを取得する（他サービスから利用）。
     *
     * @param templateId テンプレートID
     * @return テンプレートエンティティ
     */
    public WorkflowTemplateEntity getTemplateEntity(Long templateId) {
        return templateRepository.findById(templateId)
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.TEMPLATE_NOT_FOUND));
    }

    /**
     * 承認に電子印鑑が要るテンプレートかを返す。論理削除済みのテンプレートも読む（進行中の申請の判断用。F05.6 §3）。
     *
     * @param templateId テンプレートID
     * @return 電子印鑑が必須なら true
     */
    public boolean isSealRequiredIncludingDeleted(Long templateId) {
        return !templateRepository.findSealRequiredIdsIncludingDeleted(List.of(templateId)).isEmpty();
    }

    /**
     * entity 由来のスコープで ADMIN/DEPUTY_ADMIN であることを検証する（★BOLA厳禁★）。
     *
     * <p>path で渡された scopeId をそのまま信用せず、取得済み entity の scopeType/scopeId で
     * 認可する（Wave 2 トランシェ2C）。違反時は 403（COMMON_002）。</p>
     */
    private void checkAdminOnEntityScope(Long actorUserId, WorkflowTemplateEntity entity) {
        accessControlService.checkAdminOrAbove(
                actorUserId, entity.getScopeId(), WorkflowScopes.canonical(entity.getScopeType()));
    }

    /**
     * テンプレートを取得する。存在しない場合は例外をスローする。
     */
    private WorkflowTemplateEntity findTemplateOrThrow(String scopeType, Long scopeId, Long templateId) {
        return templateRepository.findByIdAndScopeTypeAndScopeId(templateId, scopeType, scopeId)
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.TEMPLATE_NOT_FOUND));
    }

    /**
     * 承認ステップの定義を検査する（件数 1〜3 は DTO の検証で見る）。承認できない申請を作れないようにするため、
     * 承認者は個人指定だけ・全員がこのスコープの申請を承認できる人であることを求める。
     *
     * @throws BusinessException COMMON_001（fieldErrors に該当の項目を載せる）
     */
    private void validateSteps(String scopeType, Long scopeId, List<TemplateStepRequest> steps) {
        List<ErrorResponse.FieldError> errors = new ArrayList<>();
        List<Integer> orders = steps.stream().map(TemplateStepRequest::getStepOrder).sorted().toList();
        if (!orders.equals(IntStream.rangeClosed(1, steps.size()).boxed().toList())) {
            errors.add(ErrorResponse.FieldError.ofKey("steps",
                    "validation.workflow.step_order_not_sequential", "ステップの順序は1からの連番で指定してください"));
        }

        Map<Integer, List<Long>> approversByIndex = new LinkedHashMap<>();
        for (int i = 0; i < steps.size(); i++) {
            TemplateStepRequest step = steps.get(i);
            String path = "steps[" + i + "].";
            EnumInputParser.parse(ApprovalType.class, step.getApprovalType(), path + "approvalType");
            if (EnumInputParser.parse(ApproverType.class, step.getApproverType(), path + "approverType")
                    != ApproverType.USER) {
                errors.add(ErrorResponse.FieldError.ofKey(path + "approverType",
                        "validation.workflow.approver_type_user_only", "承認者は個人（USER）で指定してください"));
                continue;
            }
            List<Long> approverIds = WorkflowApproverEligibility.parseUserIds(step.getApproverUserIds());
            if (approverIds.isEmpty()) {
                errors.add(ErrorResponse.FieldError.ofKey(path + "approverUserIds",
                        "validation.workflow.approvers_invalid", "承認者は1人以上を数値のIDの配列で指定してください"));
            } else if (new HashSet<>(approverIds).size() != approverIds.size()) {
                errors.add(ErrorResponse.FieldError.ofKey(path + "approverUserIds",
                        "validation.workflow.approvers_duplicated", "同じ承認者が重複しています"));
            } else {
                approversByIndex.put(i, approverIds);
            }
        }

        Set<Long> candidates = approversByIndex.values().stream().flatMap(List::stream).collect(Collectors.toSet());
        Set<Long> eligible = candidates.isEmpty() ? Set.of()
                : approverEligibility.filterEligible(scopeType, scopeId, candidates);
        approversByIndex.forEach((index, approverIds) -> {
            if (!eligible.containsAll(approverIds)) {
                // 不在と部外者を区別しない（どの ID が該当するかも返さない）
                errors.add(ErrorResponse.FieldError.ofKey("steps[" + index + "].approverUserIds",
                        "validation.workflow.approvers_not_eligible", "承認者に指定できない利用者が含まれています"));
            }
        });
        if (!errors.isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_001, errors);
        }
    }

    /**
     * ステップ定義を保存する（{@link #validateSteps} を通した後に呼ぶ）。
     */
    private List<WorkflowTemplateStepEntity> saveSteps(Long templateId, List<TemplateStepRequest> stepRequests) {
        List<WorkflowTemplateStepEntity> steps = stepRequests.stream()
                .sorted(Comparator.comparing(TemplateStepRequest::getStepOrder))
                .map(req -> (WorkflowTemplateStepEntity) WorkflowTemplateStepEntity.builder()
                        .templateId(templateId)
                        .stepOrder(req.getStepOrder())
                        .name(req.getName())
                        .approvalType(EnumInputParser.parse(ApprovalType.class, req.getApprovalType(), "approvalType"))
                        .approverType(EnumInputParser.parse(ApproverType.class, req.getApproverType(), "approverType"))
                        .approverUserIds(req.getApproverUserIds())
                        .approverRole(req.getApproverRole())
                        .autoApproveDays(req.getAutoApproveDays())
                        .build())
                .toList();

        return stepRepository.saveAll(steps);
    }

    /**
     * フィールド定義を置き換える。未指定（null）なら既存の項目を残し、空なら全て消す。
     */
    private List<WorkflowTemplateFieldEntity> replaceFields(Long templateId, List<TemplateFieldRequest> fieldRequests) {
        if (fieldRequests == null) {
            return fieldRepository.findByTemplateIdOrderBySortOrderAsc(templateId);
        }
        fieldRepository.deleteByTemplateId(templateId);
        fieldRepository.flush();
        return saveFields(templateId, fieldRequests);
    }

    /**
     * フィールド定義を保存する。
     */
    private List<WorkflowTemplateFieldEntity> saveFields(Long templateId, List<TemplateFieldRequest> fieldRequests) {
        if (fieldRequests == null || fieldRequests.isEmpty()) {
            return List.of();
        }

        List<WorkflowTemplateFieldEntity> fields = fieldRequests.stream()
                .map(req -> (WorkflowTemplateFieldEntity) WorkflowTemplateFieldEntity.builder()
                        .templateId(templateId)
                        .fieldKey(req.getFieldKey())
                        .fieldLabel(req.getFieldLabel())
                        .fieldType(EnumInputParser.parse(WorkflowFieldType.class, req.getFieldType(), "fieldType"))
                        .isRequired(req.getIsRequired())
                        .sortOrder(req.getSortOrder() != null ? req.getSortOrder() : 0)
                        .optionsJson(req.getOptionsJson())
                        .build())
                .toList();

        return fieldRepository.saveAll(fields);
    }
}
