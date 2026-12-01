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
}
