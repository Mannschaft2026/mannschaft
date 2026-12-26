package com.mannschaft.app.workflow.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.workflow.dto.ApproverResponse;
import com.mannschaft.app.workflow.dto.RequestStepResponse;
import com.mannschaft.app.workflow.dto.WorkflowRequestResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 申請の応答に承認者の表示名を入れる（CMP-261226-0021 AC-11）。
 *
 * <p>氏名の解決は共通の {@link NameResolverService} を通じて他ドメインへ届くため、{@code @Transactional} の
 * Service には置かず（番人 D-3T）、Controller が応答を受け取った後に呼ぶ（前例: {@code BudgetAlertAcknowledgerNameResolver}）。
 * チーム・組織の中の表示なので実名を使い、申請の件数に依らず 1 回で引く。退会者は解決できず null になる。</p>
 */
@Component
@RequiredArgsConstructor
public class WorkflowApproverNameEnricher {

    private final NameResolverService nameResolverService;

    /** 1 件の応答に表示名を入れた複製を返す。 */
    public WorkflowRequestResponse enrich(WorkflowRequestResponse response) {
        return enrichAll(List.of(response)).get(0);
    }

    /** ページの全件に表示名を入れた複製を返す。 */
    public Page<WorkflowRequestResponse> enrich(Page<WorkflowRequestResponse> page) {
        return new PageImpl<>(enrichAll(page.getContent()), page.getPageable(), page.getTotalElements());
    }

    private List<WorkflowRequestResponse> enrichAll(List<WorkflowRequestResponse> responses) {
        Set<Long> userIds = responses.stream()
                .map(WorkflowRequestResponse::getSteps).flatMap(Collection::stream)
                .map(RequestStepResponse::getApprovers).flatMap(Collection::stream)
                .map(ApproverResponse::getApproverUserId)
                .collect(Collectors.toSet());
        if (userIds.isEmpty()) {
            return responses;
        }
        Map<Long, String> names = nameResolverService.resolveUserFullNames(userIds);
        return responses.stream().map(response -> copyWithNames(response, names)).toList();
    }

    private static WorkflowRequestResponse copyWithNames(WorkflowRequestResponse source, Map<Long, String> names) {
        return new WorkflowRequestResponse(
                source.getId(),
                source.getTemplateId(),
                source.getScopeType(),
                source.getScopeId(),
                source.getTitle(),
                source.getStatus(),
                source.getRequestedBy(),
                source.getRequestedAt(),
                source.getCurrentStepOrder(),
                source.getFieldValues(),
                source.getVersion(),
                source.getSourceType(),
                source.getSourceId(),
                source.getCreatedAt(),
                source.getUpdatedAt(),
                source.getSteps().stream().map(step -> copyWithNames(step, names)).toList(),
                source.getIsSealRequired());
    }

    private static RequestStepResponse copyWithNames(RequestStepResponse source, Map<Long, String> names) {
        return new RequestStepResponse(
                source.getId(),
                source.getRequestId(),
                source.getStepOrder(),
                source.getApprovalType(),
                source.getStatus(),
                source.getCompletedAt(),
                source.getCreatedAt(),
                source.getApprovers().stream().map(approver -> copyWithNames(approver, names)).toList());
    }

    private static ApproverResponse copyWithNames(ApproverResponse source, Map<Long, String> names) {
        return new ApproverResponse(
                source.getId(),
                source.getRequestStepId(),
                source.getApproverUserId(),
                names.get(source.getApproverUserId()),
                source.getDecision(),
                source.getDecisionAt(),
                source.getDecisionComment(),
                source.getSealId(),
                source.getCreatedAt());
    }
}
