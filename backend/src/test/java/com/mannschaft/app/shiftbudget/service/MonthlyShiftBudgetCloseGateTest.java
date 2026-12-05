package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.budget.service.ShiftBudgetMonthlyJournalService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetFailedEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetMonthlyCloseEventRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetRecordDeferralRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.BDDMockito.willThrow;

/**
 * 月次締めの締め可否ゲート（CMP-261021-0657 の AC-1・AC-2 を CMP-260909-2152 α の締め期間で引き継ぐ）。
 *
 * <p>0657 では {@code MonthlyShiftBudgetCloseGate} が「対象月 &lt; 当月(JST)」を判定していた。α は締めの単位を
 * 組織の締め期間に置き換え、入口を手動は {@link MonthlyShiftBudgetCloseFacade}、本体を
 * {@link MonthlyShiftBudgetCloseCoordinator} に分けた。ここでは同じ保証を α の入口で確かめる。</p>
 * <ul>
 *   <li>AC-1: 期間が終わっていない締め（期間の終了日が業務日 JST より後）は 409 {@code SHIFT_BUDGET_032} で拒否し、
 *       締めの副作用（期間行の確定・Prepare・仕訳・失敗イベント）も監査ログも残さない。終了日当日以降は締められる（α 確定設計 §4.6）。</li>
 *   <li>AC-2: 判定の順は 機能フラグ → 権限（{@code SHIFT_BUDGET_027}）→ 期間（{@code SHIFT_BUDGET_032}）。
 *       バッチは段取り役の同じ締め経路（期間行の確定で終了を再検証）を通り、機能フラグ OFF の組織は締めない。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261021-0657 月次締めの締め可否ゲート（α の締め期間で引き継ぎ）")
class MonthlyShiftBudgetCloseGateTest {

    /** 画面が確認した 2026-11 の境界（月末締め）。 */
    private static final ShiftBudgetClosePeriodResolver.ExpectedBoundary NOV_SHOWN =
            new ShiftBudgetClosePeriodResolver.ExpectedBoundary(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30));

    private static final Long ORG_ID = 10L;
    private static final Long USER_ID = 7L;
    private static final YearMonth NOV = YearMonth.of(2026, 11);
    private static final YearMonth OCT = YearMonth.of(2026, 10);

    @Test
    @DisplayName("未終了の期間のエラーコードは公開済みの SHIFT_BUDGET_032 に一本化されている（036 は欠番）")
    void 未終了のエラーコードは032() {
        assertThat(ShiftBudgetErrorCode.CLOSE_PERIOD_NOT_ENDED.getCode()).isEqualTo("SHIFT_BUDGET_032");
        assertThat(ShiftBudgetErrorCode.values())
                .extracting(ShiftBudgetErrorCode::getCode)
                .doesNotContain("SHIFT_BUDGET_036")
                .containsOnlyOnce("SHIFT_BUDGET_032");
    }

    @Nested
    @DisplayName("手動締めの入口（Facade）: 機能フラグ → 権限 → 期間")
    class FacadeOrder {

        private final ShiftBudgetScopeAccessPolicy policy = mock(ShiftBudgetScopeAccessPolicy.class);
        private final ShiftBudgetFeatureService featureService = mock(ShiftBudgetFeatureService.class);
        private final MonthlyShiftBudgetCloseCoordinator coordinator = mock(MonthlyShiftBudgetCloseCoordinator.class);
        private final ShiftBudgetClosePeriodResolver periodResolver = mock(ShiftBudgetClosePeriodResolver.class);
        private final AuditLogService auditLogService = mock(AuditLogService.class);
        private final MonthlyShiftBudgetCloseFacade facade = new MonthlyShiftBudgetCloseFacade(
                policy, featureService, coordinator, periodResolver, auditLogService);
        private MockedStatic<SecurityUtils> security;

        @BeforeEach
        void setUp() {
            security = mockStatic(SecurityUtils.class);
            security.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
        }

        @AfterEach
        void tearDown() {
            security.close();
        }

        @Test
        @DisplayName("機能フラグ OFF は権限・期間を判定せず、締めも監査もしない")
        void 機能フラグが最初() {
            willThrow(new BusinessException(ShiftBudgetErrorCode.FEATURE_DISABLED))
                    .given(featureService).requireEnabled(ORG_ID);

            assertThatThrownBy(() -> facade.close(ORG_ID, NOV, NOV_SHOWN)).isInstanceOf(BusinessException.class);

            verifyNoInteractions(policy, coordinator, auditLogService);
        }

        @Test
        @DisplayName("BUDGET_ADMIN でなければ 403（027）で止め、期間の判定結果を見せない（締めも監査もしない）")
        void 権限が期間より先() {
            willThrow(new BusinessException(ShiftBudgetErrorCode.BUDGET_ADMIN_REQUIRED))
                    .given(policy).requireBudgetAdmin(USER_ID, ORG_ID);

            assertThatThrownBy(() -> facade.close(ORG_ID, NOV, NOV_SHOWN))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode())
                            .isEqualTo("SHIFT_BUDGET_027"));

            InOrder order = inOrder(featureService, policy);
            order.verify(featureService).requireEnabled(ORG_ID);
            order.verify(policy).requireBudgetAdmin(USER_ID, ORG_ID);
            verifyNoInteractions(coordinator, auditLogService);
        }

        @Test
        @DisplayName("期間が未終了（段取り役が 032）なら監査ログを残さない")
        void 未終了は監査を残さない() {
            when(coordinator.close(ORG_ID, NOV, NOV_SHOWN))
                    .thenThrow(new BusinessException(ShiftBudgetErrorCode.CLOSE_PERIOD_NOT_ENDED));

            assertThatThrownBy(() -> facade.close(ORG_ID, NOV, NOV_SHOWN))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode())
                            .isEqualTo("SHIFT_BUDGET_032"));

            InOrder order = inOrder(featureService, policy, coordinator);
            order.verify(featureService).requireEnabled(ORG_ID);
            order.verify(policy).requireBudgetAdmin(USER_ID, ORG_ID);
            order.verify(coordinator).close(ORG_ID, NOV, NOV_SHOWN);
            verifyNoInteractions(auditLogService);
        }
    }

    @Nested
    @DisplayName("締めの本体（段取り役）: 期間の終了判定")
    class CoordinatorPeriod {

        @Mock private ShiftBudgetAllocationRepository allocationRepository;
        @Mock private ShiftBudgetMonthlyCloseEventRepository eventRepository;
        @Mock private ShiftBudgetRecordDeferralRepository deferralRepository;
        @Mock private ShiftBudgetFailedEventRepository failedEventRepository;
        @Mock private ShiftBudgetClosePeriodResolver periodResolver;
        @Mock private ShiftBudgetCloseStageService stage;
        @Mock private ShiftBudgetMonthlyJournalService journalService;
        @Mock private ShiftBudgetRecordDeferralService deferralService;
        @Mock private ShiftBudgetFailedEventService failedEventService;
        @Mock private ShiftBudgetFeatureService featureService;
        @Mock private ShiftBudgetBusinessDateProvider dateProvider;
        @Mock private ShiftBudgetLockStepHooks hooks;
        @Mock private AuditLogService auditLogService;

        private MonthlyShiftBudgetCloseCoordinator coordinator;

        @BeforeEach
        void setUp() {
            coordinator = new MonthlyShiftBudgetCloseCoordinator(allocationRepository, eventRepository, deferralRepository,
                    failedEventRepository, periodResolver, stage, journalService, deferralService, failedEventService,
                    featureService, dateProvider, hooks, auditLogService);
        }

        private void periodOf(YearMonth key, LocalDate start, LocalDate end) {
            lenient().when(periodResolver.resolve(ORG_ID, key))
                    .thenReturn(new ShiftBudgetClosePeriodResolver.ResolvedPeriod(key, start, end, 0, false));
        }

        @Test
        @DisplayName("当月（期間の終了日が今日より後）は 409 SHIFT_BUDGET_032 で拒否し、期間行・Prepare・仕訳・失敗イベント・監査を一切残さない")
        void 当月は拒否し副作用なし() {
            when(dateProvider.today()).thenReturn(LocalDate.of(2026, 11, 15));
            periodOf(NOV, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30));

            assertThatThrownBy(() -> coordinator.close(ORG_ID, NOV, NOV_SHOWN))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode())
                            .isEqualTo("SHIFT_BUDGET_032"));

            verify(periodResolver, never()).ensureFixed(any(), any(), any(), any());
            verifyNoInteractions(stage, journalService, failedEventService, auditLogService, deferralService,
                    eventRepository);
        }

        @Test
        @DisplayName("未来の期間（2027-03）も 409 SHIFT_BUDGET_032 で拒否し、副作用を残さない")
        void 未来月は拒否() {
            YearMonth mar = YearMonth.of(2027, 3);
            when(dateProvider.today()).thenReturn(LocalDate.of(2026, 11, 15));
            periodOf(mar, LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 31));

            assertThatThrownBy(() -> coordinator.close(ORG_ID, mar,
                    new ShiftBudgetClosePeriodResolver.ExpectedBoundary(LocalDate.of(2027, 3, 1), LocalDate.of(2027, 3, 31))))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode())
                            .isEqualTo("SHIFT_BUDGET_032"));

            verify(periodResolver, never()).ensureFixed(any(), any(), any(), any());
            verifyNoInteractions(stage, journalService, failedEventService, auditLogService);
        }

        @Test
        @DisplayName("15日締めで終了日（11/15）を過ぎた期間 2026-11（10/16〜11/15）は拒否しない（期間の終了で判定し、暦月では判定しない）")
        void 締め日で区切った期間は暦月でなく終了日で判定する() {
            when(dateProvider.today()).thenReturn(LocalDate.of(2026, 11, 16));
            periodOf(NOV, LocalDate.of(2026, 10, 16), LocalDate.of(2026, 11, 15));
            when(periodResolver.closingDayFunction(ORG_ID)).thenReturn(k -> 15);
            when(allocationRepository.findLiveByOrgStartingOnOrBefore(eq(ORG_ID), any())).thenReturn(List.of());

            MonthlyShiftBudgetCloseCoordinator.CloseResult result = coordinator.close(ORG_ID, NOV,
                    new ShiftBudgetClosePeriodResolver.ExpectedBoundary(LocalDate.of(2026, 10, 16), LocalDate.of(2026, 11, 15)));

            assertThat(result.closedAllocations()).isZero();
            verifyNoInteractions(failedEventService);
        }

        @Test
        @DisplayName("r18 P2-2 確認した境界（10/16〜11/16）が現在の期間（10/16〜11/15）と食い違えば 409 SHIFT_BUDGET_034 で、期間行の確定も締めもしない")
        void 確認した境界と食い違えば034() {
            when(dateProvider.today()).thenReturn(LocalDate.of(2026, 11, 16));
            periodOf(NOV, LocalDate.of(2026, 10, 16), LocalDate.of(2026, 11, 15));

            assertThatThrownBy(() -> coordinator.close(ORG_ID, NOV,
                    new ShiftBudgetClosePeriodResolver.ExpectedBoundary(LocalDate.of(2026, 10, 16), LocalDate.of(2026, 11, 16))))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode())
                            .isEqualTo("SHIFT_BUDGET_034"));

            verify(periodResolver, never()).ensureFixed(any(), any(), any(), any());
            verifyNoInteractions(stage, journalService, failedEventService, auditLogService, deferralService);
        }

        @Test
        @DisplayName("バッチ（closeAll）は前日までに終了した期間だけを候補にし、機能フラグ OFF の組織は締めない")
        void バッチは同じ経路で終了済みだけ() {
            LocalDate today = LocalDate.of(2026, 11, 1);
            ShiftBudgetAllocationEntity allocation = mock(ShiftBudgetAllocationEntity.class);
            lenient().when(allocation.getId()).thenReturn(1L);
            lenient().when(allocation.getOrganizationId()).thenReturn(ORG_ID);
            when(eventRepository.findDailyCandidateAllocationIds(today.minusDays(1))).thenReturn(List.of(1L));
            when(allocationRepository.findAllById(List.of(1L))).thenReturn(List.of(allocation));
            when(featureService.isEnabled(ORG_ID)).thenReturn(false);

            MonthlyShiftBudgetCloseCoordinator.DailyCloseResult result = coordinator.closeAll(today);

            assertThat(result.closedAllocations()).isZero();
            verify(eventRepository).findDailyCandidateAllocationIds(today.minusDays(1));
            verify(periodResolver, never()).ensureFixed(any(), any(), any(), any());
            verifyNoInteractions(stage, journalService, auditLogService, failedEventService);
        }
    }
}
