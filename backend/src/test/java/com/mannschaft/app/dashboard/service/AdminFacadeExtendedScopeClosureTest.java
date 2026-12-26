package com.mannschaft.app.dashboard.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PendingInviteAdminQueryService;
import com.mannschaft.app.auth.service.UserActiveCountQueryService;
import com.mannschaft.app.budget.service.BudgetAdminSummaryQueryService;
import com.mannschaft.app.chat.service.InquiryAlertQueryService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.PendingAggregate;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.dashboard.dto.AdminActionRequiredResponse;
import com.mannschaft.app.dashboard.dto.AdminBusinessAlertScopeResponse;
import com.mannschaft.app.matching.service.MatchingAdminQueryService;
import com.mannschaft.app.membership.service.MembershipStatsQueryService;
import com.mannschaft.app.moderation.service.ReportScopeStatsQueryService;
import com.mannschaft.app.payment.service.PaymentAdminQueryService;
import com.mannschaft.app.reservation.service.ReservationAdminAlertQueryService;
import com.mannschaft.app.reservation.service.ReservationAdminQueryService;
import com.mannschaft.app.role.service.InviteIssuerPolicy;
import com.mannschaft.app.shift.service.ShiftManageAccessGate;
import com.mannschaft.app.shift.service.ShiftRequestAdminQueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: 管理者向けの集約（承認待ち・管理者レンズ）が、範囲外が閉じている間は
 * 範囲外（予約・シフト・マッチング・支払・予算・通報）の Query Service を呼ばず、該当項目を応答から外すことを確かめる。
 */
@DisplayName("陣 A3-3: 管理者集約 facade の範囲外閉鎖")
class AdminFacadeExtendedScopeClosureTest {

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;

    @Nested
    @ExtendWith(MockitoExtension.class)
    @DisplayName("AdminActionRequiredFacade")
    class ActionRequired {
        @Mock private AccessControlService accessControlService;
        @Mock private ReservationAdminQueryService reservationAdminQueryService;
        @Mock private ShiftRequestAdminQueryService shiftRequestAdminQueryService;
        @Mock private ShiftManageAccessGate shiftManageAccessGate;
        @Mock private com.mannschaft.app.reservation.service.ReservationManageAccessGate reservationManageAccessGate;
        @Mock private MatchingAdminQueryService matchingAdminQueryService;
        @Mock private PaymentAdminQueryService paymentAdminQueryService;
        @Mock private PendingInviteAdminQueryService pendingInviteAdminQueryService;
        @Mock private InviteIssuerPolicy inviteIssuerPolicy;
        @Mock private ExtendedScopeGate extendedScopeGate;
        @InjectMocks private AdminActionRequiredFacade facade;

        @BeforeEach
        void closed() {
            lenient().when(extendedScopeGate.isOpen()).thenReturn(false);
        }

        @Test
        @DisplayName("team 閉鎖中: 予約・シフト・マッチングを呼ばず欄も出さない。再招待依頼（範囲内）は残る")
        void teamは範囲外を呼ばない() {
            given(inviteIssuerPolicy.canIssue(USER_ID, TEAM_ID, "TEAM")).willReturn(true);
            given(pendingInviteAdminQueryService.reissueRequestsFor(eq("TEAM"), eq(TEAM_ID), eq("t"), anyInt()))
                    .willReturn(new PendingAggregate(2, List.of()));

            AdminActionRequiredResponse res = facade.getAdminActionRequired(USER_ID, "TEAM", TEAM_ID, "t", 3);

            assertThat(res.domains()).extracting(AdminActionRequiredResponse.DomainSection::domain)
                    .containsExactly("INVITE_REISSUE");
            assertThat(res.totalPending()).isEqualTo(2);
            verifyNoInteractions(reservationAdminQueryService, shiftRequestAdminQueryService,
                    shiftManageAccessGate, reservationManageAccessGate, matchingAdminQueryService,
                    paymentAdminQueryService);
        }

        @Test
        @DisplayName("organization 閉鎖中: 支払を呼ばず欄も出さない（0 件の欄で埋めない）")
        void orgは支払を呼ばない() {
            AdminActionRequiredResponse res =
                    facade.getAdminActionRequired(USER_ID, "ORGANIZATION", ORG_ID, "o", 3);

            assertThat(res.domains()).isEmpty();
            assertThat(res.totalPending()).isZero();
            verifyNoInteractions(paymentAdminQueryService, reservationAdminQueryService,
                    shiftRequestAdminQueryService, matchingAdminQueryService);
        }

        @Test
        @DisplayName("閉鎖中でも入口認可は従来どおり（違反は伝播）")
        void 閉鎖中でも認可は先に通す() {
            BusinessException denied = new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
            org.mockito.Mockito.doThrow(denied).when(accessControlService).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");

            assertThatThrownBy(() -> facade.getAdminActionRequired(USER_ID, "TEAM", TEAM_ID, "t", 3))
                    .isSameAs(denied);
            verifyNoInteractions(reservationAdminQueryService);
        }
    }

    @Nested
    @ExtendWith(MockitoExtension.class)
    @DisplayName("AdminLensSummaryFacade")
    class Lens {
        @Mock private AccessControlService accessControlService;
        @Mock private PaymentAdminQueryService paymentAdminQueryService;
        @Mock private ReservationAdminAlertQueryService reservationAdminAlertQueryService;
        @Mock private InquiryAlertQueryService inquiryAlertQueryService;
        @Mock private ReportScopeStatsQueryService reportScopeStatsQueryService;
        @Mock private MembershipStatsQueryService membershipStatsQueryService;
        @Mock private UserActiveCountQueryService userActiveCountQueryService;
        @Mock private ReservationAdminQueryService reservationAdminQueryService;
        @Mock private BudgetAdminSummaryQueryService budgetAdminSummaryQueryService;
        @Mock private ExtendedScopeGate extendedScopeGate;
        @Mock private com.mannschaft.app.reservation.service.ReservationManageAccessGate reservationManageAccessGate;
        @InjectMocks private AdminLensSummaryFacade facade;

        @BeforeEach
        void closed() {
            lenient().when(extendedScopeGate.isOpen()).thenReturn(false);
            lenient().when(extendedScopeGate.isClosed()).thenReturn(true);
        }

        private void assertGate(Executable call) {
            assertThatThrownBy(call::execute).isInstanceOfSatisfying(BusinessException.class,
                    e -> assertThat(e.getErrorCode().getCode()).isEqualTo("FEATURE_GATE_001"));
        }

        @Test
        @DisplayName("支払・予約・予算・通報だけの項目は FEATURE_GATE_001（範囲外の Query Service も認可も呼ばない）")
        void 範囲外だけの項目は閉じる() {
            assertGate(() -> facade.getOrgPaymentSummary(USER_ID, ORG_ID));
            assertGate(() -> facade.getTeamReservationSummary(USER_ID, TEAM_ID));
            assertGate(() -> facade.getTeamBudgetSummary(USER_ID, TEAM_ID));
            assertGate(() -> facade.getOrgBudgetSummary(USER_ID, ORG_ID));
            assertGate(() -> facade.getReportStats(USER_ID, "TEAM", TEAM_ID));
            assertGate(() -> facade.getReportStats(USER_ID, "ORGANIZATION", ORG_ID));

            verifyNoInteractions(paymentAdminQueryService, reservationAdminQueryService,
                    budgetAdminSummaryQueryService, reportScopeStatsQueryService, accessControlService);
        }

        @Test
        @DisplayName("業務アラート: 予約件数を数えず項目ごと外す（未読問い合わせは範囲内で残る）")
        void 業務アラートは予約を外す() throws Exception {
            given(inquiryAlertQueryService.unreadInquiriesForTeam(USER_ID, TEAM_ID)).willReturn(4L);
            given(inquiryAlertQueryService.unreadInquiriesForOrg(USER_ID, ORG_ID)).willReturn(1L);

            AdminBusinessAlertScopeResponse team = facade.getTeamBusinessAlert(USER_ID, TEAM_ID);
            AdminBusinessAlertScopeResponse org = facade.getOrgBusinessAlert(USER_ID, ORG_ID);

            assertThat(team.newReservations()).isNull();
            assertThat(team.unreadInquiries()).isEqualTo(4L);
            assertThat(org.newReservations()).isNull();
            String json = new ObjectMapper().writeValueAsString(team);
            assertThat(json).doesNotContain("new_reservations").contains("\"unread_inquiries\":4");
            verifyNoInteractions(reservationAdminAlertQueryService, reservationManageAccessGate);
        }

        @Test
        @DisplayName("開いていれば従来どおり予約件数を返す")
        void 開いていれば予約件数を返す() throws Exception {
            given(extendedScopeGate.isOpen()).willReturn(true);
            given(reservationManageAccessGate.canManage(USER_ID, TEAM_ID)).willReturn(true);
            given(reservationAdminAlertQueryService.newReservationsForTeam(TEAM_ID)).willReturn(3L);
            given(inquiryAlertQueryService.unreadInquiriesForTeam(any(), any())).willReturn(0L);

            AdminBusinessAlertScopeResponse team = facade.getTeamBusinessAlert(USER_ID, TEAM_ID);

            assertThat(team.newReservations()).isEqualTo(3L);
            assertThat(new ObjectMapper().writeValueAsString(team)).contains("\"new_reservations\":3");
        }
    }
}
