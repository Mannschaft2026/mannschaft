package com.mannschaft.app.workflow.api;

import com.mannschaft.app.workflow.WorkflowStatus;
import com.mannschaft.app.workflow.dto.CreateWorkflowRequestRequest;
import com.mannschaft.app.workflow.repository.WorkflowRequestRepository;
import com.mannschaft.app.workflow.repository.WorkflowTemplateRepository;
import com.mannschaft.app.workflow.service.WorkflowRequestService;
import lombok.RequiredArgsConstructor;
import org.springframework.modulith.NamedInterface;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Objects;

/** 公開予算の警告を起点に、ワークフロー所有の独立TXで一度だけ起票・提出する。 */
@Service
@NamedInterface("shift-budget-alert-workflow")
@RequiredArgsConstructor
public class ShiftBudgetAlertWorkflowApi {
    private static final String SOURCE_TYPE = "BUDGET_THRESHOLD_ALERT";
    private static final String SCOPE_TYPE = "ORGANIZATION";

    private final WorkflowTemplateRepository templates;
    private final WorkflowRequestRepository requests;
    private final WorkflowRequestService workflow;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public long startOnce(long organizationId, long templateId, long alertId, long allocationId, int threshold) {
        if (organizationId <= 0 || templateId <= 0 || alertId <= 0 || allocationId <= 0
                || (threshold != 100 && threshold != 120)) {
            throw new IllegalArgumentException("公開予算ワークフローの起点が不正です");
        }
        // 一つの警告は発火時に確定した同じテンプレートを使うため、並行した起票をこの行で直列化する。
        templates.lockOrganizationTemplate(templateId, organizationId).orElseThrow();
        var existing = requests.findBySourceTypeAndSourceId(SOURCE_TYPE, alertId).orElse(null);
        if (existing != null) {
            if (!SCOPE_TYPE.equals(existing.getScopeType()) || !Objects.equals(existing.getScopeId(), organizationId)
                    || !Objects.equals(existing.getTemplateId(), templateId)) {
                throw new IllegalStateException("公開予算のワークフロー起点と既存申請が一致しません");
            }
            if (existing.getStatus() == WorkflowStatus.DRAFT) {
                return workflow.submitRequest(SCOPE_TYPE, organizationId, existing.getId()).getId();
            }
            return existing.getId();
        }
        var request = new CreateWorkflowRequestRequest(templateId,
                String.format("シフト予算 超過承認 (allocation #%d, %d%%)", allocationId, threshold),
                null, SOURCE_TYPE, alertId);
        long requestId = workflow.createRequest(SCOPE_TYPE, organizationId, null, request).getId();
        return workflow.submitRequest(SCOPE_TYPE, organizationId, requestId).getId();
    }
}
