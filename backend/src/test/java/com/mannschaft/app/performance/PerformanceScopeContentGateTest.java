package com.mannschaft.app.performance;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.performance.dto.SelfRecordRequest;
import com.mannschaft.app.performance.service.PerformanceRecordService;
import com.mannschaft.app.performance.repository.PerformanceRecordRepository;
import com.mannschaft.app.performance.service.PerformanceExportService;
import com.mannschaft.app.performance.service.PerformanceMetricService;
import com.mannschaft.app.performance.service.PerformanceStatsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261124-0159 PR-W6: パフォーマンス管理の読み取りが共通の門（親チーム上限を含む）を通ること。
 * 門が拒否したら、統計・成績・エクスポートの取得にも、チームの指標の取得にも進まない。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W6 performance の門")
class PerformanceScopeContentGateTest {

    private static final Long TEAM_ID = 10L;
    private static final Long USER_ID = 30L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private AccessControlService accessControlService;
    @Mock private PerformanceRecordRepository recordRepository;
    @Mock private PerformanceMetricService metricService;

    @InjectMocks private com.mannschaft.app.performance.controller.PerformanceMetricController metricController;
    @InjectMocks private PerformanceStatsService statsService;
    @InjectMocks private PerformanceExportService exportService;
    @InjectMocks private PerformanceRecordService recordService;
    @Mock private MembershipScopeQueryService membershipScopeQueryService;
    @Mock private com.mannschaft.app.common.NameResolverService nameResolverService;

    @BeforeEach
    void gateDenies() {
        org.mockito.Mockito.lenient().doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(scopeContentAccessGate).checkRegularMemberContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    private static void assertDenied(Throwable t) {
        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_002);
    }

    @Test
    @DisplayName("チーム統計・メンバー成績・スケジュール／活動記録の成績: 門が拒否したら指標も記録も取得しない")
    void statsReads() {
        assertThatThrownBy(() -> statsService.getTeamStats(TEAM_ID, USER_ID, null, null, null))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> statsService.getMemberPerformance(TEAM_ID, 2L, USER_ID, null, null))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> statsService.getSchedulePerformance(TEAM_ID, 3L, USER_ID))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> statsService.getActivityPerformance(TEAM_ID, 4L, USER_ID))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository, metricService);
        verify(accessControlService, never()).checkMembership(any(), any(), any());
    }

    @Test
    @DisplayName("記録のエクスポート（件数・CSV）: 門が拒否したら記録を取得しない")
    void exportReads() {
        assertThatThrownBy(() -> exportService.countExportRecords(TEAM_ID, USER_ID, null, null, null, null))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
        assertThatThrownBy(() -> exportService.exportCsv(new java.io.PrintWriter(new java.io.StringWriter()),
                TEAM_ID, USER_ID, null, null, null, null)).satisfies(PerformanceScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository, metricService);
    }

    @Test
    @DisplayName("自分の成績（teamId 指定）: 管理者ロールだけ残って在籍を失った人は、上限を越える非公開チームでは拒否")
    void roleOnlyAdminBeyondCapIsDenied() {
        // 在籍を失ってロールだけ残った人は、門の isScopeAdminOrAbove が上限込みで false を返す
        when(scopeContentAccessGate.isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).thenReturn(false);
        assertThatThrownBy(() -> statsService.getMyPerformance(USER_ID, TEAM_ID, null, null))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository);
    }

    @Test
    @DisplayName("自分の成績（teamId 指定なしの横断）: 上限を越えるチームは集計の前に除かれる")
    void crossTeamAggregationExcludesBeyondCapTeams() {
        when(membershipScopeQueryService.findActiveTeamIds(USER_ID)).thenReturn(java.util.List.of(TEAM_ID));
        when(scopeContentAccessGate.isSystemAdmin(USER_ID)).thenReturn(false);
        when(scopeContentAccessGate.findTeamIdsBeyondContentCap(USER_ID, java.util.List.of(TEAM_ID)))
                .thenReturn(java.util.Set.of(TEAM_ID));
        assertThat(statsService.getMyPerformance(USER_ID, null, null, null)).isEmpty();
        verifyNoInteractions(nameResolverService);
        verifyNoInteractions(recordRepository, metricService);
    }

    @Test
    @DisplayName("自己記録の作成: 応答に指標を含むため、門が拒否したら指標を取得しない")
    void selfRecordIsGated() {
        assertThatThrownBy(() -> recordService.createSelfRecord(TEAM_ID, USER_ID, org.mockito.Mockito.mock(SelfRecordRequest.class)))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
        verifyNoInteractions(metricService);
    }

    @Test
    @DisplayName("自分の成績（teamId 指定）: 管理者でも在籍でもない人は拒否（SYSTEM_ADMIN でもない）")
    void nonMemberIsDenied() {
        when(scopeContentAccessGate.isSystemAdmin(USER_ID)).thenReturn(false);
        when(scopeContentAccessGate.isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM")).thenReturn(false);
        when(scopeContentAccessGate.canAccessScopeContent(USER_ID, TEAM_ID, "TEAM")).thenReturn(false);
        assertThatThrownBy(() -> statsService.getMyPerformance(USER_ID, TEAM_ID, null, null))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
    }

    @Test
    @DisplayName("管理者専用の書き込み（応答に中身を返す）: 管理者ロールだけ残って上限を越える人は拒否し、何も書かない")
    void roleOnlyAdminWriteIsDenied() {
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isScopeAdminOrAbove(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(false);
        assertThatThrownBy(() -> recordService.createRecord(TEAM_ID, USER_ID, null))
                .satisfies(PerformanceScopeContentGateTest::assertDenied);
        verifyNoInteractions(recordRepository);
    }

    @Test
    @DisplayName("指標の作成（管理者専用の書き込み）: ロールだけ残って上限を越える人は、サービスを呼ぶ前にコントローラーで 403")
    void metricCreateBeyondCapIsDeniedBeforeService() {
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        String.valueOf(USER_ID), "n/a", java.util.List.of()));
        try {
            assertThatThrownBy(() -> metricController.createMetric(TEAM_ID, null))
                    .satisfies(PerformanceScopeContentGateTest::assertDenied);
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
        verifyNoInteractions(metricService);
    }

    @Test
    @DisplayName("指標の更新・無効化: 上限による拒否は不在の指標と同じ 404 METRIC_NOT_FOUND（応答の差でチームの存在を判別させない）")
    void metricUpdateBeyondCapLooksLikeNotFound() {
        org.mockito.Mockito.lenient().when(scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(USER_ID, TEAM_ID, "TEAM"))
                .thenReturn(true);
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        String.valueOf(USER_ID), "n/a", java.util.List.of()));
        try {
            assertThatThrownBy(() -> metricController.updateMetric(TEAM_ID, 5L, null))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(PerformanceErrorCode.METRIC_NOT_FOUND));
            assertThatThrownBy(() -> metricController.deactivateMetric(TEAM_ID, 5L))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode())
                            .isEqualTo(PerformanceErrorCode.METRIC_NOT_FOUND));
        } finally {
            org.springframework.security.core.context.SecurityContextHolder.clearContext();
        }
        verifyNoInteractions(metricService);
    }
}
