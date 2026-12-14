package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 所有スコープの状態を確認できない場合に、理由取得を続行しないことを確認する。 */
@ExtendWith(MockitoExtension.class)
class RecruitmentNoShowWaiverDetailFacadeTest {

    @Mock private AccessControlService accessControl;
    @Mock private RecruitmentNoShowWaiverDetailQueryService details;
    @Mock private TeamWaiverScopeLifecycleQuery teamLifecycle;
    @Mock private OrganizationWaiverScopeLifecycleQuery organizationLifecycle;
    /** 親チーム上限の共通の門（CMP-261124-0159 PR-W9）。canAccessScopeContent・isBeyondTeamContentCap・isSystemAdmin の既定は false。 */
    @Mock
    private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks private RecruitmentNoShowWaiverDetailFacade facade;

    @Test
    void ownerReadFailureDoesNotReturnAnErasedReasonResponse() {
        UUID operationId = UUID.randomUUID();
        Long userId = 234L;
        Long scopeId = 345L;
        var unavailable = new DataAccessResourceFailureException("スコープ状態の接続に失敗");
        given(accessControl.isActiveUser(userId)).willReturn(true);
        given(details.findTargetDetailReference(operationId, userId)).willReturn(
                Optional.of(new RecruitmentNoShowWaiverReference(operationId, RecruitmentScopeType.TEAM, scopeId)));
        given(teamLifecycle.readCommittedState(scopeId)).willThrow(unavailable);

        assertThatThrownBy(() -> facade.forTarget(operationId, userId))
                .isInstanceOf(IllegalStateException.class)
                .satisfies(failure -> assertThat(failure.getCause()).isSameAs(unavailable));
        verify(details, never()).findForTarget(any(), any(), anyBoolean());
    }

    /**
     * CMP-261124-0159 PR-W9: 在籍を失いロールだけが残った管理者（非公開チームの親チーム上限越え）には、監査詳細を読ませず
     * 不在と同一の 404 にする。詳細の問い合わせへは進まない。
     */
    @Test
    void scopeAuditDetailIsConcealedFromRoleOnlyAdminBeyondTheTeamCap() {
        UUID operationId = UUID.randomUUID();
        Long viewerId = 456L;
        Long scopeId = 567L;
        given(accessControl.isAdminOrAbove(viewerId, scopeId, "TEAM")).willReturn(true);
        given(accessControl.hasAdminOrPermissionInScope(org.mockito.ArgumentMatchers.eq(viewerId),
                org.mockito.ArgumentMatchers.eq(scopeId), org.mockito.ArgumentMatchers.eq("TEAM"),
                org.mockito.ArgumentMatchers.anyString())).willReturn(true);
        given(scopeContentAccessGate.isBeyondTeamContentCap(viewerId, scopeId, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> facade.forScope(operationId, RecruitmentScopeType.TEAM, scopeId, viewerId))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
        verify(details, never()).findScopeAuditDetailReference(any(), any(), any());
    }

    /** 上限内の管理者は従来どおり詳細の問い合わせへ進む（公開チームの結果は本戦役前と同一）。 */
    @Test
    void scopeAuditDetailProceedsForAdminWithinTheTeamCap() {
        UUID operationId = UUID.randomUUID();
        Long viewerId = 456L;
        Long scopeId = 567L;
        given(accessControl.isAdminOrAbove(viewerId, scopeId, "TEAM")).willReturn(true);
        given(accessControl.hasAdminOrPermissionInScope(org.mockito.ArgumentMatchers.eq(viewerId),
                org.mockito.ArgumentMatchers.eq(scopeId), org.mockito.ArgumentMatchers.eq("TEAM"),
                org.mockito.ArgumentMatchers.anyString())).willReturn(true);
        given(scopeContentAccessGate.isBeyondTeamContentCap(viewerId, scopeId, "TEAM")).willReturn(false);
        given(details.findScopeAuditDetailReference(operationId, RecruitmentScopeType.TEAM, scopeId))
                .willReturn(Optional.empty());

        assertThatThrownBy(() -> facade.forScope(operationId, RecruitmentScopeType.TEAM, scopeId, viewerId))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
        verify(details).findScopeAuditDetailReference(operationId, RecruitmentScopeType.TEAM, scopeId);
    }
}
