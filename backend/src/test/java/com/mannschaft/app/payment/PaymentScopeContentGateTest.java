package com.mannschaft.app.payment;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.TeamContentCapGuard;
import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.payment.controller.TeamAccessRequirementController;
import com.mannschaft.app.payment.controller.TeamContentPaymentGateController;
import com.mannschaft.app.payment.controller.TeamFeeStatementController;
import com.mannschaft.app.payment.controller.TeamMembershipSubscriptionController;
import com.mannschaft.app.payment.controller.TeamPaymentAdvanceController;
import com.mannschaft.app.payment.controller.TeamPaymentBeneficiarySettingController;
import com.mannschaft.app.payment.controller.TeamPaymentController;
import com.mannschaft.app.payment.controller.TeamPaymentExportController;
import com.mannschaft.app.payment.controller.TeamPaymentItemController;
import com.mannschaft.app.payment.controller.TeamPaymentRequestController;
import com.mannschaft.app.payment.controller.TeamPaymentSummaryController;
import com.mannschaft.app.payment.service.AccessRequirementService;
import com.mannschaft.app.payment.service.ContentPaymentGateService;
import com.mannschaft.app.payment.service.FeeStatementService;
import com.mannschaft.app.payment.service.MemberPaymentService;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
import com.mannschaft.app.payment.service.PaymentBeneficiarySettingService;
import com.mannschaft.app.payment.service.PaymentCsvExportService;
import com.mannschaft.app.payment.service.PaymentItemService;
import com.mannschaft.app.payment.service.PaymentRequestPaymentCoordinator;
import com.mannschaft.app.payment.service.PaymentRequestService;
import com.mannschaft.app.payment.service.PaymentSummaryService;
import com.mannschaft.app.payment.service.TeamPaymentAdvanceService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-261124-0159 PR-W4（AC-0159-25）: チームの支払い系の読み取り 13 経路が、親チーム上限の門を通ることの結線テスト。
 *
 * <p>実際の判定（部外者と同一応答・公開チームの回帰・8 区分）は {@code PaymentScopeContentAccessMatrixIT} が実 DB で固定する。
 * 本テストは「各経路が、従来の認可に加えて門／上限を必ず呼び、拒否されたら下流（サービス）へ進まない」ことを、
 * 経路ごとに固定する（結線の欠落・順序の入れ替わりを DB なしで検出する）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-261124-0159 PR-W4 payment の読み取り経路の門の結線（AC-0159-25）")
class PaymentScopeContentGateTest {

    private static final Long USER_ID = 7L;
    private static final Long TEAM_ID = 11L;
    private static final Long ITEM_ID = 21L;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock private TeamContentCapGuard teamContentCapGuard;
    @Mock private AccessControlService accessControlService;

    @Mock private AccessRequirementService accessRequirementService;
    @Mock private ContentPaymentGateService contentPaymentGateService;
    @Mock private MemberPaymentService memberPaymentService;
    @Mock private PaymentItemService paymentItemService;
    @Mock private PaymentSummaryService paymentSummaryService;
    @Mock private FeeStatementService feeStatementService;
    @Mock private PdfGeneratorService pdfGeneratorService;
    @Mock private MembershipSubscriptionService membershipSubscriptionService;
    @Mock private TeamPaymentAdvanceService teamPaymentAdvanceService;
    @Mock private PaymentBeneficiarySettingService settingService;
    @Mock private PaymentCsvExportService paymentCsvExportService;
    @Mock private PaymentRequestService paymentRequestService;
    @Mock private PaymentRequestPaymentCoordinator paymentCoordinator;

    @InjectMocks private TeamAccessRequirementController accessRequirementController;
    @InjectMocks private TeamContentPaymentGateController contentGateController;
    @InjectMocks private TeamPaymentController paymentController;
    @InjectMocks private TeamPaymentItemController paymentItemController;
    @InjectMocks private TeamPaymentSummaryController summaryController;
    @InjectMocks private TeamFeeStatementController feeStatementController;
    @InjectMocks private TeamMembershipSubscriptionController subscriptionController;
    @InjectMocks private TeamPaymentAdvanceController advanceController;
    @InjectMocks private TeamPaymentBeneficiarySettingController beneficiaryController;
    @InjectMocks private TeamPaymentExportController exportController;
    @InjectMocks private TeamPaymentRequestController requestController;

    private MockedStatic<SecurityUtils> securityUtils;

    @BeforeEach
    void setUp() {
        securityUtils = Mockito.mockStatic(SecurityUtils.class);
        securityUtils.when(SecurityUtils::getCurrentUserId).thenReturn(USER_ID);
    }

    @AfterEach
    void tearDown() {
        securityUtils.close();
    }

    private BusinessException denied() {
        return new BusinessException(CommonErrorCode.COMMON_002);
    }

    /** 門（在籍＋上限）で拒否される。従来の checkMembership が通っても、門が拒否すれば下流へ進まない。 */
    private void gateDenies() {
        doThrow(denied()).when(scopeContentAccessGate).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
    }

    @Nested
    @DisplayName("会員が読める 5 経路は checkScopeContentAccess（門）を通る（R-payment-1・2・8・10・13）")
    class MemberReadRoutes {

        @Test
        @DisplayName("R-payment-1 アクセス要件: 門が拒否したらサービスへ進まない")
        void accessRequirements() {
            gateDenies();
            assertThatThrownBy(() -> accessRequirementController.getAccessRequirements(TEAM_ID))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(accessRequirementService);
        }

        @Test
        @DisplayName("R-payment-2 コンテンツゲート一覧: 門が拒否したらサービスへ進まない")
        void contentGates() {
            gateDenies();
            assertThatThrownBy(() -> contentGateController.listContentGates(TEAM_ID, null, 0, 50))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(contentPaymentGateService);
        }

        @Test
        @DisplayName("R-payment-8 支払い状況一覧: 門が拒否したら項目の検索にもサービスにも進まない")
        void payments() {
            gateDenies();
            assertThatThrownBy(() -> paymentController.listPayments(TEAM_ID, ITEM_ID, null, 0, 50))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(paymentItemService, memberPaymentService);
        }

        @Test
        @DisplayName("R-payment-10 支払い項目一覧: 門が拒否したらサービスへ進まない")
        void paymentItems() {
            gateDenies();
            assertThatThrownBy(() -> paymentItemController.listPaymentItems(TEAM_ID, 0, 20))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(paymentItemService);
        }

        @Test
        @DisplayName("R-payment-13 支払いサマリー（集計）: 門が拒否したら集計しない")
        void paymentSummary() {
            gateDenies();
            assertThatThrownBy(() -> summaryController.getPaymentSummary(TEAM_ID))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(paymentSummaryService);
        }

        @Test
        @DisplayName("5 経路とも、門が許可したときは従来どおりサービスを呼ぶ（門を ADMIN 専用などに狭めない）")
        void gateAllowedCallsService() {
            accessRequirementController.getAccessRequirements(TEAM_ID);
            summaryController.getPaymentSummary(TEAM_ID);
            verify(scopeContentAccessGate, Mockito.times(2)).checkScopeContentAccess(USER_ID, TEAM_ID, "TEAM");
            verify(accessRequirementService).getTeamAccessRequirements(TEAM_ID);
            verify(paymentSummaryService).getTeamPaymentSummary(TEAM_ID);
        }

        @Test
        @DisplayName("従来の checkMembership を直接呼ばない（門に一本化。番人 ScopeContentAccessGateCoverageTest と同じ趣旨）")
        void noDirectCheckMembership() {
            accessRequirementController.getAccessRequirements(TEAM_ID);
            summaryController.getPaymentSummary(TEAM_ID);
            Mockito.verify(accessControlService, Mockito.never())
                    .checkMembership(Mockito.anyLong(), Mockito.anyLong(), Mockito.anyString());
        }
    }

    @Nested
    @DisplayName("管理者専用の 8 経路は従来の管理者判定に加えて親チーム上限を AND する（在籍なし・ロール残存の管理者）")
    class AdminOnlyReadRoutes {

        private void capDenies() {
            doThrow(denied()).when(teamContentCapGuard).requireWithinCap(USER_ID, TEAM_ID);
        }

        @Test
        @DisplayName("R-payment-4 月次手数料明細: 上限を越えるなら明細を引かない")
        void feeStatement() {
            capDenies();
            assertThatThrownBy(() -> feeStatementController.getFeeStatement(TEAM_ID, null))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(feeStatementService);
        }

        @Test
        @DisplayName("R-payment-3 月次手数料明細 PDF: 上限を越えるなら PDF を作らない")
        void feeStatementPdf() {
            capDenies();
            assertThatThrownBy(() -> feeStatementController.downloadFeeStatementPdf(TEAM_ID, null))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(feeStatementService, pdfGeneratorService);
        }

        @Test
        @DisplayName("R-payment-5 継続課金一覧: 上限を越えるなら一覧を引かない")
        void membershipSubscriptions() {
            capDenies();
            assertThatThrownBy(() -> subscriptionController.listTeamSubscriptions(TEAM_ID, null))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(membershipSubscriptionService);
        }

        @Test
        @DisplayName("R-payment-7 会費受益者制限設定: 上限を越えるなら設定を引かない")
        void beneficiarySetting() {
            capDenies();
            assertThatThrownBy(() -> beneficiaryController.getSetting(TEAM_ID))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(settingService);
        }

        @Test
        @DisplayName("R-payment-9 支払い明細 CSV: 項目の存在・帰属の確認の後に上限を判定し、越えるなら CSV を生成しない")
        void exportCsv() {
            capDenies();
            assertThatThrownBy(() -> exportController.exportPaymentsCsv(TEAM_ID, ITEM_ID))
                    .isInstanceOf(BusinessException.class);
            verify(paymentItemService).findByIdAndTeamIdOrThrow(ITEM_ID, TEAM_ID);
            verifyNoInteractions(paymentCsvExportService);
        }

        @Test
        @DisplayName("R-payment-9 支払い明細 CSV: 他チームの支払い項目 ID は CSV を生成する前に帰属検証で止める（越境）")
        void exportCsvChecksItemBelongsToTeam() {
            doThrow(new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND))
                    .when(paymentItemService).findByIdAndTeamIdOrThrow(ITEM_ID, TEAM_ID);
            assertThatThrownBy(() -> exportController.exportPaymentsCsv(TEAM_ID, ITEM_ID))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(paymentCsvExportService);
            verifyNoInteractions(teamContentCapGuard);
        }

        @Test
        @DisplayName("R-payment-6 立替/精算一覧: 上限を越えるなら従来の非管理者と同じ拒否コードで、サービスへ進まない")
        void paymentAdvances() {
            doThrow(new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM))
                    .when(teamContentCapGuard).requireWithinCap(USER_ID, TEAM_ID,
                            MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
            assertThatThrownBy(() -> advanceController.list(TEAM_ID))
                    .isInstanceOf(BusinessException.class);
            verifyNoInteractions(teamPaymentAdvanceService);
        }

        @Test
        @DisplayName("R-payment-12 受信した協会請求の一覧: 上限を越えるなら従来の非管理者と同じ拒否コードで、サービスへ進まない")
        void paymentRequestList() {
            doThrow(new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM))
                    .when(teamContentCapGuard).requireWithinCap(USER_ID, TEAM_ID,
                            MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
            assertThatThrownBy(() -> requestController.list(TEAM_ID)).isInstanceOf(BusinessException.class);
            verifyNoInteractions(paymentRequestService);
        }

        @Test
        @DisplayName("R-payment-11 受信した協会請求の詳細: 不在 ID は上限の判定より先に不在応答（公開範囲で変わらない）")
        void paymentRequestDetailAbsentIdBeforeCap() {
            UUID id = UUID.randomUUID();
            doThrow(new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOUND))
                    .when(paymentRequestService).requireRequestOfTeam(TEAM_ID, id);
            assertThatThrownBy(() -> requestController.detail(TEAM_ID, id)).isInstanceOf(BusinessException.class);
            verifyNoInteractions(teamContentCapGuard);
            verify(paymentRequestService, Mockito.never()).viewByTeam(TEAM_ID, id, USER_ID);
        }

        @Test
        @DisplayName("R-payment-11 受信した協会請求の詳細: 存在確認の後に上限を判定し、越えるなら VIEWED への遷移（書き込み）を起こさない")
        void paymentRequestDetail() {
            doThrow(new BusinessException(MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM))
                    .when(teamContentCapGuard).requireWithinCap(USER_ID, TEAM_ID,
                            MembershipBillingErrorCode.PAYMENT_REQUEST_NOT_FOR_THIS_TEAM);
            UUID id = UUID.randomUUID();
            assertThatThrownBy(() -> requestController.detail(TEAM_ID, id))
                    .isInstanceOf(BusinessException.class);
            verify(paymentRequestService).requireRequestOfTeam(TEAM_ID, id);
            verify(paymentRequestService, Mockito.never()).viewByTeam(TEAM_ID, id, USER_ID);
        }

        @Test
        @DisplayName("上限の内側なら従来どおり（従来の管理者判定も必ず呼ぶ。上限だけで管理者判定を置き換えない）")
        void withinCapKeepsAdminCheck() {
            assertThat(feeStatementController).isNotNull();
            feeStatementController.getFeeStatement(TEAM_ID, null);
            verify(accessControlService).checkAdminOrAbove(USER_ID, TEAM_ID, "TEAM");
            verify(teamContentCapGuard).requireWithinCap(USER_ID, TEAM_ID);
            verify(feeStatementService).getTeamFeeStatement(TEAM_ID, null);
        }
    }
}
