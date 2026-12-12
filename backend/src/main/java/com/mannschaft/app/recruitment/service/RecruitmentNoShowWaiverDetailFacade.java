package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverScopeAuditDetailResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverSystemAuditDetailResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverTargetDetailResponse;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.util.Optional;
import java.util.UUID;

/** 欠席免除の詳細に対し、閲覧者ごとの認可と原文の存続状態を判定する非TX入口。 */
@Service
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverDetailFacade {

    private static final String PERMISSION = "MANAGE_RECRUITMENT_PENALTIES";

    private final AccessControlService accessControlService;
    /** 管理者判定に親チーム上限を AND する共通の門（CMP-261124-0159 PR-W9）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final RecruitmentNoShowWaiverDetailQueryService details;
    private final TeamWaiverScopeLifecycleQuery teamLifecycle;
    private final OrganizationWaiverScopeLifecycleQuery organizationLifecycle;

    /** 本人のみ。現役の本人と操作UUIDを同じ条件で検索する。 */
    public RecruitmentNoShowWaiverTargetDetailResponse forTarget(UUID operationId, Long viewerUserId) {
        if (!accessControlService.isActiveUser(viewerUserId)) {
            throw notFound();
        }
        RecruitmentNoShowWaiverReference reference = details.findTargetDetailReference(operationId, viewerUserId)
                .orElseThrow(RecruitmentNoShowWaiverDetailFacade::notFound);
        return details.findForTarget(operationId, viewerUserId, hasLiveReasonScope(reference))
                .orElseThrow(RecruitmentNoShowWaiverDetailFacade::notFound);
    }

    /** 既存の自スコープ監査閲覧資格に加え、同スコープの免除権限を要求する。 */
    public RecruitmentNoShowWaiverScopeAuditDetailResponse forScope(
            UUID operationId, RecruitmentScopeType scopeType, Long scopeId, Long viewerUserId) {
        if ((scopeType != RecruitmentScopeType.TEAM && scopeType != RecruitmentScopeType.ORGANIZATION)
                || !accessControlService.isAdminOrAbove(viewerUserId, scopeId, scopeType.name())
                || !accessControlService.hasAdminOrPermissionInScope(viewerUserId, scopeId, scopeType.name(), PERMISSION)
                // 在籍を失いロールだけが残った管理者には、非公開チーム（MEMBERS_AND_ABOVE）の監査を読ませない（不在と同一の 404）。
                || scopeContentAccessGate.isBeyondTeamContentCap(viewerUserId, scopeId, scopeType.name())) {
            throw notFound();
        }
        RecruitmentNoShowWaiverReference reference = details.findScopeAuditDetailReference(operationId, scopeType, scopeId)
                .orElseThrow(RecruitmentNoShowWaiverDetailFacade::notFound);
        if (!hasLiveReasonScope(reference)) {
            throw notFound();
        }
        return details.findForScope(operationId, scopeType, scopeId, true)
                .orElseThrow(RecruitmentNoShowWaiverDetailFacade::notFound);
    }

    /** SYSTEM_ADMINにだけ、保存済みの内部計算事実を開示する。 */
    public RecruitmentNoShowWaiverSystemAuditDetailResponse forSystem(UUID operationId, Long viewerUserId) {
        accessControlService.checkSystemAdmin(viewerUserId);
        RecruitmentNoShowWaiverReference reference = details.findSystemAuditDetailReference(operationId)
                .orElseThrow(RecruitmentNoShowWaiverDetailFacade::notFound);
        return details.findForSystem(operationId, hasLiveReasonScope(reference))
                .orElseThrow(RecruitmentNoShowWaiverDetailFacade::notFound);
    }

    private boolean hasLiveReasonScope(RecruitmentNoShowWaiverReference reference) {
        try {
            Optional<ScopeClosureState> state = switch (reference.scopeType()) {
                case TEAM -> teamLifecycle.readCommittedState(reference.scopeId());
                case ORGANIZATION -> organizationLifecycle.readCommittedState(reference.scopeId());
                case GLOBAL, PERSONAL -> Optional.empty();
            };
            return state.filter(scope -> !scope.deleted()).isPresent();
        } catch (DataAccessException | TransactionException e) {
            // 確認できない状態を消去済みと表示させず、理由を読まずに5xxで失敗する。
            throw new IllegalStateException("募集免除理由の所有スコープの状態を確認できません", e);
        }
    }

    private static BusinessException notFound() {
        return new BusinessException(CommonErrorCode.COMMON_005);
    }
}
