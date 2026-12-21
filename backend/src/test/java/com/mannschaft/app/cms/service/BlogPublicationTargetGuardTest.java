package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;

/**
 * {@link BlogPublicationTargetGuard}（申請先の門）の単体テスト（CMP-261216-1649 AC-61e。試練）。
 *
 * <p>チーム・組織の同時指定は、掲載申請の入力（{@code PublicationRequestApplyRequest} の Bean Validation）で
 * HTTP からは 400 になり到達しない。それでも門の防御として「指定された掲載先の全てが適格であること」を、
 * 本体の {@link BlogPublicationTargetGuard#assertPublishable} に直接固定する。</p>
 *
 * <p>撤去する共有の委譲の殻の単体テストが、殻を通して確かめていた 3 件を、殻を介さず本体へ移した。
 * 他ドメインの Service は外部境界として mock する（門そのものは実物）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261216-1649 AC-61e BlogPublicationTargetGuard 単体テスト（試練）")
class BlogPublicationTargetGuardTest {

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 11L;
    private static final Long ORG_ID = 22L;

    @Mock
    private TeamService teamService;
    @Mock
    private OrganizationService organizationService;
    @Mock
    private AccessControlService accessControlService;

    private BlogPublicationTargetGuard guard;

    @BeforeEach
    void setUp() {
        guard = new BlogPublicationTargetGuard(teamService, organizationService, accessControlService);
    }

    private void teamEligible() {
        lenient().when(teamService.findTeamSummary(TEAM_ID)).thenReturn(Optional.of(new TeamService.TeamSummary("t", false)));
        lenient().when(accessControlService.isRegularMemberOrAbove(USER_ID, TEAM_ID, "TEAM")).thenReturn(true);
    }

    private void orgEligible(boolean member) {
        lenient().when(organizationService.findOrganizationSummary(ORG_ID))
                .thenReturn(Optional.of(new OrganizationService.OrganizationSummary("o", false)));
        lenient().when(accessControlService.isRegularMemberOrAbove(USER_ID, ORG_ID, "ORGANIZATION")).thenReturn(member);
    }

    @Test
    @DisplayName("AC-61e: 同時指定でチームが不適格ならチームの拒否（404 CMS_024）")
    void 同時指定でチームが不適格ならチームの404() {
        given(accessControlService.isRegularMemberOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        lenient().when(teamService.findTeamSummary(TEAM_ID)).thenReturn(Optional.of(new TeamService.TeamSummary("t", false)));
        orgEligible(true);

        assertThatThrownBy(() -> guard.assertPublishable(USER_ID, TEAM_ID, ORG_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(CmsErrorCode.TEAM_NOT_FOUND));
    }

    @Test
    @DisplayName("AC-61e: 同時指定でチームが適格・組織が不適格なら組織の拒否（404 CMS_025）")
    void 同時指定で組織だけ不適格なら組織の404() {
        teamEligible();
        orgEligible(false);

        assertThatThrownBy(() -> guard.assertPublishable(USER_ID, TEAM_ID, ORG_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(CmsErrorCode.ORG_NOT_FOUND));
    }

    @Test
    @DisplayName("AC-61e: 同時指定で両方が適格なら通る")
    void 同時指定で両方適格なら通る() {
        teamEligible();
        orgEligible(true);

        assertThatCode(() -> guard.assertPublishable(USER_ID, TEAM_ID, ORG_ID)).doesNotThrowAnyException();
    }
}
