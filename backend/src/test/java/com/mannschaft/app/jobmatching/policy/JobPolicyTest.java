package com.mannschaft.app.jobmatching.policy;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.jobmatching.entity.JobPostingEntity;
import com.mannschaft.app.jobmatching.enums.VisibilityScope;
import com.mannschaft.app.role.service.RoleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link JobPolicy#canApply} の在籍判定が共通の門（親チーム上限つき）を通ることの単体テスト
 * （CMP-261124-0159 PR-W9・AC-0159-25）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("JobPolicy 応募資格の親チーム上限（CMP-261124-0159 PR-W9）")
class JobPolicyTest {

    private static final Long USER_ID = 11L;
    private static final Long OWNER_ID = 12L;
    private static final Long TEAM_ID = 100L;

    @Mock private AccessControlService accessControlService;
    @Mock private RoleService roleService;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

    @InjectMocks
    private JobPolicy policy;

    private static JobPostingEntity posting(VisibilityScope scope) {
        JobPostingEntity posting = mock(JobPostingEntity.class);
        org.mockito.Mockito.lenient().when(posting.getCreatedByUserId()).thenReturn(OWNER_ID);
        org.mockito.Mockito.lenient().when(posting.getTeamId()).thenReturn(TEAM_ID);
        org.mockito.Mockito.lenient().when(posting.getVisibilityScope()).thenReturn(scope);
        return posting;
    }

    @Test
    @DisplayName("TEAM_MEMBERS_SUPPORTERS: 共通の門が許可すれば応募できる。上限越え（非公開チームの在籍サポーター等）は応募できない")
    void teamMembersSupporters_followsGate() {
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        assertThat(policy.canApply(USER_ID, posting(VisibilityScope.TEAM_MEMBERS_SUPPORTERS))).isTrue();

        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        assertThat(policy.canApply(USER_ID, posting(VisibilityScope.TEAM_MEMBERS_SUPPORTERS))).isFalse();
    }

    @Test
    @DisplayName("TEAM_MEMBERS: 門が許可し、かつサポーターでなければ応募できる。門が拒否すれば（サポーター判定へ進まず）応募できない")
    void teamMembers_gateThenSupporterCheck() {
        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        given(accessControlService.isSupporter(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        assertThat(policy.canApply(USER_ID, posting(VisibilityScope.TEAM_MEMBERS))).isTrue();

        given(accessControlService.isSupporter(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
        assertThat(policy.canApply(USER_ID, posting(VisibilityScope.TEAM_MEMBERS))).isFalse();

        given(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        org.mockito.Mockito.clearInvocations(accessControlService);
        assertThat(policy.canApply(USER_ID, posting(VisibilityScope.TEAM_MEMBERS))).isFalse();
        verify(accessControlService, never()).isSupporter(USER_ID, TEAM_ID, "TEAM");
    }

    @Test
    @DisplayName("自分の求人・null・未対応の公開範囲は従来どおり応募できない（門を引かない）")
    void unchangedRejections() {
        assertThat(policy.canApply(OWNER_ID, posting(VisibilityScope.TEAM_MEMBERS_SUPPORTERS))).isFalse();
        assertThat(policy.canApply(null, posting(VisibilityScope.TEAM_MEMBERS_SUPPORTERS))).isFalse();
        assertThat(policy.canApply(USER_ID, null)).isFalse();
        verify(scopeContentAccessGate, never()).canAccessScopeContent(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }
}
