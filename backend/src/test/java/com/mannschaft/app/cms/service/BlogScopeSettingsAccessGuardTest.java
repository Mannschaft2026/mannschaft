package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.organization.OrgErrorCode;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261207-0833: ブログ設定の門 {@link BlogScopeSettingsAccessGuard} の判定順（不存在 404 → 管理者は通す →
 * 所属者は 403 → 部外者は 404）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261207-0833 BlogScopeSettingsAccessGuard の判定順")
class BlogScopeSettingsAccessGuardTest {

    private static final Long USER = 10L;
    private static final Long SCOPE = 20L;

    @Mock
    private TeamService teamService;
    @Mock
    private OrganizationService organizationService;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private ScopeContentAccessGate scopeContentAccessGate;
    @InjectMocks
    private BlogScopeSettingsAccessGuard guard;

    @Test
    @DisplayName("チームの ADMIN / MANAGE_CONTENT の DEPUTY（hasAdminOrDelegatedPermissionInScope が真）は通す")
    void チームの管理者は通す() {
        given(accessControlService.hasAdminOrDelegatedPermissionInScope(USER, SCOPE, "TEAM", "MANAGE_CONTENT")).willReturn(true);

        assertThatCode(() -> guard.requireScopeManager(true, SCOPE, USER)).doesNotThrowAnyException();
        verify(teamService).assertActiveTeamExists(SCOPE);
        verify(scopeContentAccessGate, never()).canAccessScopeContent(anyLong(), anyLong(), anyString());
    }

    @Test
    @DisplayName("組織の管理者は ORGANIZATION で判定して通す")
    void 組織の管理者は通す() {
        given(accessControlService.hasAdminOrDelegatedPermissionInScope(USER, SCOPE, "ORGANIZATION", "MANAGE_CONTENT"))
                .willReturn(true);

        assertThatCode(() -> guard.requireScopeManager(false, SCOPE, USER)).doesNotThrowAnyException();
        verify(organizationService).assertActiveOrganizationExists(SCOPE);
    }

    @Test
    @DisplayName("管理者でない所属者は 403 COMMON_002")
    void 所属者は403() {
        given(accessControlService.hasAdminOrDelegatedPermissionInScope(USER, SCOPE, "TEAM", "MANAGE_CONTENT")).willReturn(false);
        given(scopeContentAccessGate.canAccessScopeContent(USER, SCOPE, "TEAM")).willReturn(true);

        assertThatThrownBy(() -> guard.requireScopeManager(true, SCOPE, USER))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002));
    }

    @Test
    @DisplayName("部外者はチームなら 404 CMS_024、組織なら 404 CMS_025")
    void 部外者は404() {
        given(accessControlService.hasAdminOrDelegatedPermissionInScope(any(), any(), anyString(), anyString())).willReturn(false);
        given(scopeContentAccessGate.canAccessScopeContent(any(), any(), anyString())).willReturn(false);

        assertThatThrownBy(() -> guard.requireScopeManager(true, SCOPE, USER))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.TEAM_NOT_FOUND));
        assertThatThrownBy(() -> guard.requireScopeManager(false, SCOPE, USER))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.ORG_NOT_FOUND));
    }

    @Test
    @DisplayName("不存在・ACTIVE でないスコープは、権限を引く前に部外者と同じ 404 に畳む")
    void 不存在は先に404() {
        willThrow(new BusinessException(TeamErrorCode.TEAM_001)).given(teamService).assertActiveTeamExists(SCOPE);
        willThrow(new BusinessException(OrgErrorCode.ORG_001)).given(organizationService)
                .assertActiveOrganizationExists(SCOPE);

        assertThatThrownBy(() -> guard.requireScopeManager(true, SCOPE, USER))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.TEAM_NOT_FOUND));
        assertThatThrownBy(() -> guard.requireScopeManager(false, SCOPE, USER))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> org.assertj.core.api.Assertions.assertThat(e.getErrorCode()).isEqualTo(CmsErrorCode.ORG_NOT_FOUND));
        verify(accessControlService, never()).hasAdminOrDelegatedPermissionInScope(any(), any(), anyString(), anyString());
    }
}
