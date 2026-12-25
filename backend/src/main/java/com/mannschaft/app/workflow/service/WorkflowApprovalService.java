package com.mannschaft.app.workflow.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.seal.spi.OwnedSeal;
import com.mannschaft.app.workflow.ApprovalType;
import com.mannschaft.app.workflow.ApproverDecision;
import com.mannschaft.app.workflow.WorkflowErrorCode;
import com.mannschaft.app.workflow.WorkflowScopes;
import com.mannschaft.app.workflow.WorkflowStatus;
import com.mannschaft.app.workflow.dto.ApprovalDecisionRequest;
import com.mannschaft.app.workflow.dto.WorkflowRequestResponse;
import com.mannschaft.app.workflow.entity.WorkflowRequestApproverEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestStepEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestApproverRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestStepRepository;
import com.mannschaft.app.workflow.repository.WorkflowTemplateStepRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * ワークフロー承認サービス。承認・却下の判断とステップ進行ロジックを担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WorkflowApprovalService {

    private final WorkflowRequestRepository requestRepository;
    private final WorkflowRequestStepRepository requestStepRepository;
    private final WorkflowRequestApproverRepository approverRepository;
    private final WorkflowTemplateStepRepository templateStepRepository;
    private final WorkflowTemplateService templateService;
    private final WorkflowRequestResponseAssembler responseAssembler;
    /** 親チーム公開範囲（MEMBERS_AND_ABOVE）を中身の閲覧上限にする共通の門（CMP-261124-0159 PR-W8）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 承認判断を行う。
     *
     * <p>認可（Wave 2 トランシェ2C）: URL にスコープを含まないため、まず entity 由来の
     * scopeType/scopeId で操作者がスコープのメンバー/ADMIN であることを検証し、
     * 非所属者には 404（REQUEST_NOT_FOUND）で存在秘匿する（申請ID列挙・なりすまし承認の根治）。
     * その上で、現在ステップの指定承認者でなければ 403（NOT_APPROVER）。</p>
     *
     * @param requestId 申請ID
     * @param userId    承認者ユーザーID
     * @param request   判断リクエスト
     * @param ownedSeal 指定された印鑑を操作者本人の有効な印鑑として照合した結果（本人の印鑑でなければ空）
     * @return 更新された申請レスポンス
     */
    @Transactional
    public WorkflowRequestResponse decide(Long requestId, Long userId, ApprovalDecisionRequest request,
                                          Optional<OwnedSeal> ownedSeal) {
        WorkflowRequestEntity requestEntity = requestRepository.findById(requestId)
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.REQUEST_NOT_FOUND));

        String canonicalScope = WorkflowScopes.canonical(requestEntity.getScopeType());
        // 親チーム上限（非公開チームの中身）を ADMIN の判定にも AND する（在籍なし・ロール残存の人を通さない）。
        boolean scopeVisible = scopeContentAccessGate.canAccessScopeContent(userId, requestEntity.getScopeId(), canonicalScope)
                || (scopeContentAccessGate.isScopeAdminOrAbove(userId, requestEntity.getScopeId(), canonicalScope)
                && !scopeContentAccessGate.isBeyondTeamContentCap(userId, requestEntity.getScopeId(), canonicalScope));
        if (!scopeVisible) {
            // 非所属者にはステータス等の内部状態も観測させない（存在秘匿 → 404）
            throw new BusinessException(WorkflowErrorCode.REQUEST_NOT_FOUND);
        }

        if (requestEntity.getStatus() != WorkflowStatus.IN_PROGRESS) {
            throw new BusinessException(WorkflowErrorCode.INVALID_STATUS_TRANSITION);
        }

        WorkflowRequestStepEntity currentStep = requestStepRepository
                .findByRequestIdAndStepOrder(requestId, requestEntity.getCurrentStepOrder())
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.STEP_NOT_FOUND));

        WorkflowRequestApproverEntity approver = approverRepository
                .findByRequestStepIdAndApproverUserId(currentStep.getId(), userId)
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.NOT_APPROVER));

        if (approver.hasDecided()) {
            throw new BusinessException(WorkflowErrorCode.ALREADY_DECIDED);
        }

        ApproverDecision decision = EnumInputParser.parse(ApproverDecision.class, request.getDecision(), "decision");

        if (decision == ApproverDecision.APPROVED) {
            approver.approve(request.getComment(), resolveSealId(requestEntity, request, ownedSeal));
        } else if (decision == ApproverDecision.REJECTED) {
            approver.reject(request.getComment());
        } else {
            throw new BusinessException(WorkflowErrorCode.INVALID_STATUS_TRANSITION);
        }

        approverRepository.save(approver);

        evaluateStepCompletion(requestEntity, currentStep);

        WorkflowRequestEntity saved = requestRepository.save(requestEntity);
        log.info("ワークフロー承認判断: requestId={}, userId={}, decision={}", requestId, userId, decision);
        return responseAssembler.assemble(saved);
    }

    /**
     * 承認に記録する印鑑を決める。押印必須なのに指定が無ければ {@code SEAL_REQUIRED}。指定があるときは、押印必須でなくても
     * 本人の有効な印鑑だけを受け付け、他人の印鑑・不在・削除済みは区別せず {@code INVALID_SEAL} で拒む
     * （存在のオラクルを作らない）。押印の要否は論理削除済みのテンプレートからも読む（F05.6 §3）。
     */
    private Long resolveSealId(WorkflowRequestEntity requestEntity, ApprovalDecisionRequest request,
                               Optional<OwnedSeal> ownedSeal) {
        if (request.getSealId() == null) {
            if (templateService.isSealRequiredIncludingDeleted(requestEntity.getTemplateId())) {
                throw new BusinessException(WorkflowErrorCode.SEAL_REQUIRED);
            }
            return null;
        }
        return ownedSeal.map(OwnedSeal::sealId)
                .orElseThrow(() -> new BusinessException(WorkflowErrorCode.INVALID_SEAL));
    }

    /**
     * ステップの完了を評価し、次のステップへ進行または申請を完了する。
     *
     * <p>承認方式も次のステップも、提出時に写した申請側のステップだけで決める。提出後にテンプレートのステップを
     * 変更・削除しても、進行中の申請は提出時の段数・方式で最後まで進む（CMP-261226-0021 AC-6）。</p>
     */
    private void evaluateStepCompletion(WorkflowRequestEntity requestEntity,
                                         WorkflowRequestStepEntity currentStep) {
        ApprovalType approvalType = resolveApprovalType(requestEntity, currentStep);
        long totalApprovers = approverRepository.countByRequestStepId(currentStep.getId());
        long approvedCount = approverRepository.countByRequestStepIdAndDecision(
                currentStep.getId(), ApproverDecision.APPROVED);
        long rejectedCount = approverRepository.countByRequestStepIdAndDecision(
                currentStep.getId(), ApproverDecision.REJECTED);

        boolean stepApproved;
        boolean stepRejected;

        if (approvalType == ApprovalType.ALL) {
            stepApproved = approvedCount == totalApprovers;
            stepRejected = rejectedCount > 0;
        } else {
            stepApproved = approvedCount > 0;
            stepRejected = rejectedCount == totalApprovers;
        }

        if (stepRejected) {
            currentStep.reject();
            requestStepRepository.save(currentStep);
            requestEntity.reject();
            return;
        }

        if (stepApproved) {
            currentStep.approve();
            requestStepRepository.save(currentStep);

            Optional<WorkflowRequestStepEntity> nextStep = requestStepRepository
                    .findByRequestIdOrderByStepOrderAsc(requestEntity.getId()).stream()
                    .filter(step -> step.getStepOrder() > currentStep.getStepOrder())
                    .findFirst();

            if (nextStep.isPresent()) {
                requestEntity.advanceStep(nextStep.get().getStepOrder());
                nextStep.get().startProgress();
                requestStepRepository.save(nextStep.get());
            } else {
                requestEntity.approve();
            }
        }
    }

    /** 判定に使う承認方式。テンプレートのステップは、方式が未保存の旧行のときだけ参照する。 */
    private ApprovalType resolveApprovalType(WorkflowRequestEntity requestEntity, WorkflowRequestStepEntity step) {
        return step.effectiveApprovalType(step.getApprovalType() != null ? List.of()
                : templateStepRepository.findByTemplateIdOrderByStepOrderAsc(requestEntity.getTemplateId()));
    }
}
