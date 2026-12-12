package com.mannschaft.app.gamification;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.gamification.controller.GamificationBadgeController;
import com.mannschaft.app.gamification.controller.GamificationConfigController;
import com.mannschaft.app.gamification.controller.GamificationPointController;
import com.mannschaft.app.gamification.controller.GamificationPointRuleController;
import com.mannschaft.app.gamification.controller.GamificationRankingController;
import com.mannschaft.app.gamification.controller.GamificationSettingController;
import com.mannschaft.app.gamification.service.GamificationBadgeService;
import com.mannschaft.app.gamification.service.GamificationConfigService;
import com.mannschaft.app.gamification.service.GamificationPointRuleService;
import com.mannschaft.app.gamification.service.GamificationPointService;
import com.mannschaft.app.gamification.service.GamificationRankingService;
import com.mannschaft.app.gamification.service.GamificationSettingService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-W6: ゲーミフィケーションの読み取りが共通の門（親チーム上限を含む）を通ること。
 * 門が拒否したら、バッジ・ポイント・ランキング・設定の取得に進まない。管理者専用の読み取りは、
 * 在籍を失って管理者ロールだけ残った人にも上限を AND する。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W6 gamification の門")
class GamificationScopeContentGateTest {

    private static final Long TEAM_ID = 10L;
    private static final Long USER_ID = 30L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @Mock private GamificationBadgeService badgeService;
    @Mock private GamificationConfigService configService;
    @Mock private GamificationPointService pointService;
    @Mock private GamificationPointRuleService ruleService;
    @Mock private GamificationRankingService rankingService;
    @Mock private GamificationSettingService settingService;
    @Mock private GamificationMapper mapper;

    @InjectMocks private GamificationBadgeController badgeController;
    @InjectMocks private GamificationConfigController configController;
    @InjectMocks private GamificationPointController pointController;
    @InjectMocks private GamificationPointRuleController ruleController;
    @InjectMocks private GamificationRankingController rankingController;
    @InjectMocks private GamificationSettingController settingController;

    @BeforeEach
    void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(String.valueOf(USER_ID), "n/a", List.of()));
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private void gateDenies() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    private static void assertDenied(Throwable t) {
        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("自分・指定ユーザーのバッジ、自分のポイント・履歴、ランキング、自分の設定: 門が拒否したら取得に進まない")
    void memberReads() {
        gateDenies();
        assertThatThrownBy(() -> badgeController.getMyBadges(TEAM_ID))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> badgeController.getUserBadges(TEAM_ID, 2L))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> pointController.getMyPointSummary(TEAM_ID))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> pointController.getMyPointHistory(TEAM_ID, null, 20))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> rankingController.getRanking(TEAM_ID, null, null))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> settingController.getMySetting(TEAM_ID))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        verifyNoInteractions(badgeService, pointService, rankingService, settingService);
        verify(accessControlService, never()).checkMembership(any(), any(), any());
    }

    @Test
    @DisplayName("管理者専用（バッジ一覧・チーム設定・ポイントルール）: 管理者ロールだけ残って在籍を失った人は、上限を越える非公開チームでは拒否")
    void roleOnlyAdminBeyondCapIsDenied() {
        when(scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(USER_ID, TEAM_ID, "TEAM")).thenReturn(true);
        assertThatThrownBy(() -> badgeController.list(TEAM_ID))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> configController.get(TEAM_ID))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> ruleController.list(TEAM_ID))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        verifyNoInteractions(badgeService, configService, ruleService);
    }

    @Test
    @DisplayName("管理者専用: 管理者権限が無ければ従来どおり拒否（上限の判定へ進まない）")
    void nonAdminIsDeniedByRole() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(accessControlService).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
        assertThatThrownBy(() -> badgeController.list(TEAM_ID))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        verifyNoInteractions(badgeService);
        verify(scopeContentAccessGate, never()).isBeyondTeamContentCapUnlessSystemAdmin(any(), any(), any());
    }

    @Test
    @DisplayName("管理者専用の書き込み（応答に中身を返す）: 管理者ロールだけ残って上限を越える人は拒否し、何も書かない")
    void roleOnlyAdminWriteIsDenied() {
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        assertThatThrownBy(() -> ruleController.create(TEAM_ID, null))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> configController.update(TEAM_ID, null))
                .satisfies(GamificationScopeContentGateTest::assertDenied);
        verifyNoInteractions(ruleService, configService);
    }
}
