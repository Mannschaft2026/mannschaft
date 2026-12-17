package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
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
 * {@link BlogShareTargetGuard} の単体テスト（CMP-261202-1738）。
 *
 * <p>チーム・組織の同時指定は {@code SharePostRequest} の Bean Validation で HTTP からは到達不能だが、
 * 門の防御として「指定された共有先の全てが適格であること」を直接固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("BlogShareTargetGuard 単体テスト")
class BlogShareTargetGuardTest {

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 11L;
    private static final Long ORG_ID = 22L;

    @Mock
    private TeamService teamService;
    @Mock
    private OrganizationService organizationService;
    @Mock
    private AccessControlService accessControlService;

    private BlogShareTargetGuard guard;

    /** CMP-261207-0834: 判定の本体は掲載申請の門へ移り、本クラスは委譲の殻になった。本体ごと組み立てて検査する。 */
    @org.junit.jupiter.api.BeforeEach
    void setUp() {
        guard = new BlogShareTargetGuard(
                new BlogPublicationTargetGuard(teamService, organizationService, accessControlService));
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
    @DisplayName("同時指定でチームが適格・組織が不適格なら組織の拒否（CMS_025）")
    void 同時指定で組織だけ不適格なら組織の404() {
        teamEligible();
        orgEligible(false);

        assertThatThrownBy(() -> guard.assertShareable(USER_ID, TEAM_ID, ORG_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(CmsErrorCode.ORG_NOT_FOUND));
    }

    @Test
    @DisplayName("同時指定でチームが不適格ならチームの拒否（CMS_024）")
    void 同時指定でチームが不適格ならチームの404() {
        given(accessControlService.isRegularMemberOrAbove(USER_ID, TEAM_ID, "TEAM")).willReturn(false);
        lenient().when(teamService.findTeamSummary(TEAM_ID)).thenReturn(Optional.of(new TeamService.TeamSummary("t", false)));
        orgEligible(true);

        assertThatThrownBy(() -> guard.assertShareable(USER_ID, TEAM_ID, ORG_ID))
                .isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode()).isEqualTo(CmsErrorCode.TEAM_NOT_FOUND));
    }

    @Test
    @DisplayName("同時指定で両方が適格なら通る")
    void 同時指定で両方適格なら通る() {
        teamEligible();
        orgEligible(true);

        assertThatCode(() -> guard.assertShareable(USER_ID, TEAM_ID, ORG_ID)).doesNotThrowAnyException();
    }
}
