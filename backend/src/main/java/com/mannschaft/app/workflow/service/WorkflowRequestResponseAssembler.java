package com.mannschaft.app.workflow.service;

import com.mannschaft.app.workflow.WorkflowMapper;
import com.mannschaft.app.workflow.dto.RequestStepResponse;
import com.mannschaft.app.workflow.dto.WorkflowRequestResponse;
import com.mannschaft.app.workflow.entity.WorkflowRequestApproverEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestEntity;
import com.mannschaft.app.workflow.entity.WorkflowRequestStepEntity;
import com.mannschaft.app.workflow.repository.WorkflowRequestApproverRepository;
import com.mannschaft.app.workflow.repository.WorkflowRequestStepRepository;
import com.mannschaft.app.workflow.repository.WorkflowTemplateRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 申請の応答（ステップ・承認者・押印の要否を含む）を組み立てる（CMP-261226-0021）。
 *
 * <p>ステップ・承認者・押印の要否は、申請の件数に依らず一括で引く（一覧で件数ぶん照会しない）。
 * 承認者の表示名は他ドメインの情報なので、ここでは入れず {@link WorkflowApproverNameEnricher} が後から入れる。</p>
 */
@Component
@RequiredArgsConstructor
public class WorkflowRequestResponseAssembler {

    private final WorkflowRequestStepRepository requestStepRepository;
    private final WorkflowRequestApproverRepository approverRepository;
    private final WorkflowTemplateRepository templateRepository;
    private final WorkflowMapper workflowMapper;

    /** 1 件の申請の応答を組み立てる。 */
    public WorkflowRequestResponse assemble(WorkflowRequestEntity request) {
        return assembleAll(List.of(request)).get(0);
    }

    /** 複数の申請の応答を入力順に組み立てる。 */
    public List<WorkflowRequestResponse> assembleAll(List<WorkflowRequestEntity> requests) {
        if (requests.isEmpty()) {
            return List.of();
        }
        List<WorkflowRequestStepEntity> steps = requestStepRepository
                .findByRequestIdInOrderByRequestIdAscStepOrderAsc(
                        requests.stream().map(WorkflowRequestEntity::getId).toList());
        Map<Long, List<WorkflowRequestStepEntity>> stepsByRequest =
                steps.stream().collect(Collectors.groupingBy(WorkflowRequestStepEntity::getRequestId));
        Map<Long, List<WorkflowRequestApproverEntity>> approversByStep = steps.isEmpty() ? Map.of()
                : approverRepository.findByRequestStepIdInOrderByIdAsc(
                                steps.stream().map(WorkflowRequestStepEntity::getId).toList())
                        .stream().collect(Collectors.groupingBy(WorkflowRequestApproverEntity::getRequestStepId));
        Set<Long> sealRequiredTemplateIds = new HashSet<>(templateRepository.findSealRequiredIdsIncludingDeleted(
                requests.stream().map(WorkflowRequestEntity::getTemplateId).collect(Collectors.toSet())));

        return requests.stream()
                .map(request -> workflowMapper.toRequestDetailResponse(
                        request,
                        stepsByRequest.getOrDefault(request.getId(), List.of()).stream()
                                .map(step -> toStepResponse(step,
                                        approversByStep.getOrDefault(step.getId(), List.of())))
                                .toList(),
                        sealRequiredTemplateIds.contains(request.getTemplateId())))
                .toList();
    }

    private RequestStepResponse toStepResponse(WorkflowRequestStepEntity step,
                                               List<WorkflowRequestApproverEntity> approvers) {
        return new RequestStepResponse(
                step.getId(),
                step.getRequestId(),
                step.getStepOrder(),
                step.effectiveApprovalType().name(),
                step.getStatus().name(),
                step.getCompletedAt(),
                step.getCreatedAt(),
                workflowMapper.toApproverResponseList(approvers));
    }
}
