package com.mannschaft.app.payment;

import com.mannschaft.app.auth.service.ParentalConsentService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.family.service.CareLinkService;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate;
import com.mannschaft.app.payment.service.PaymentBeneficiarySettingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link PaymentBeneficiaryEligibilityGate} の単体テスト（純 Mockito・CMP-261202-0850）。
 *
 * <p>受益者が項目スコープの所属者かの判定（authorizePayment=払い手の権原とは別段）と、
 * 項目取得 GET の閲覧可否（本人または保護者として子が適格）を検証する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentBeneficiaryEligibilityGate 単体テスト")
class PaymentBeneficiaryEligibilityGateTest {

    @Mock private AccessControlService accessControlService;
    @Mock private PaymentBeneficiarySettingService paymentBeneficiarySettingService;
    @Mock private OrganizationMembershipService organizationMembershipService;
    @Mock private ParentalConsentService parentalConsentService;
    @Mock private CareLinkService careLinkService;

    private PaymentBeneficiaryEligibilityGate gate;

    @BeforeEach
    void wireEligibilityGate() {
        var scopeAccess = new ScopeContentAccessGate(accessControlService, null, null, organizationMembershipService,
                parentalConsentService, careLinkService);
        gate = new PaymentBeneficiaryEligibilityGate(null, scopeAccess, paymentBeneficiarySettingService,
                parentalConsentService, careLinkService);
    }

    private static final Long VIEWER_ID = 100L;
    private static final Long BENEFICIARY_ID = 200L;
    private static final Long TEAM_ID = 1L;
    private static final Long ORG_ID = 2L;

    private void assertNotFound(Long teamId, Long orgId) {
        assertThat(gate.isBeneficiaryEligible(BENEFICIARY_ID, teamId, orgId)).isFalse();
        assertThatThrownBy(() -> gate.requireBeneficiaryEligible(BENEFICIARY_ID, teamId, orgId))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);
    }

    @Nested
    @DisplayName("受益者スコープ適格（requireBeneficiaryEligible / isBeneficiaryEligible）")
    class BeneficiaryEligibility {

        @Test
        @DisplayName("[AC1] TEAM・会員のみ ON: TEAM の MEMBER 以上なら適格（例外なし）")
        void チーム会員は適格() {
            given(paymentBeneficiarySettingService.isMemberOnly(TEAM_ID, null)).willReturn(true);
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);

            assertThat(gate.isBeneficiaryEligible(BENEFICIARY_ID, TEAM_ID, null)).isTrue();
            gate.requireBeneficiaryEligible(BENEFICIARY_ID, TEAM_ID, null);
        }

        @Test
        @DisplayName("[AC3] TEAM: 非所属は PAYMENT_001")
        void チーム非所属は404() {
            given(paymentBeneficiarySettingService.isMemberOnly(TEAM_ID, null)).willReturn(true);
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(false);

            assertNotFound(TEAM_ID, null);
        }

        @Test
        @DisplayName("[AC7] 会員のみ ON: 純 SUPPORTER（MEMBER 未満）は PAYMENT_001（応援者可の経路は評価しない）")
        void 会員のみONのサポーターは404() {
            given(paymentBeneficiarySettingService.isMemberOnly(TEAM_ID, null)).willReturn(true);
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(false);

            assertNotFound(TEAM_ID, null);
            verify(accessControlService, never()).isMemberOrDescendant(any(), any(), any(), anyBoolean());
        }

        @Test
        @DisplayName("[AC7] 会員のみ OFF: 応援者も適格（isMemberOrDescendant に委譲）・退会済み/非所属は非適格")
        void 会員のみOFFは応援者も可() {
            given(paymentBeneficiarySettingService.isMemberOnly(TEAM_ID, null)).willReturn(false);
            given(accessControlService.isMemberOrDescendant(BENEFICIARY_ID, TEAM_ID, "TEAM", false)).willReturn(true);
            assertThat(gate.isBeneficiaryEligible(BENEFICIARY_ID, TEAM_ID, null)).isTrue();

            given(accessControlService.isMemberOrDescendant(BENEFICIARY_ID, TEAM_ID, "TEAM", false)).willReturn(false);
            assertNotFound(TEAM_ID, null);
        }

        @Test
        @DisplayName("[AC6] ORG・会員のみ ON: 組織の直接 MEMBER は適格")
        void 組織直接会員は適格() {
            given(paymentBeneficiarySettingService.isMemberOnly(null, ORG_ID)).willReturn(true);
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, ORG_ID, "ORGANIZATION", "MEMBER")).willReturn(true);

            assertThat(gate.isBeneficiaryEligible(BENEFICIARY_ID, null, ORG_ID)).isTrue();
            verifyNoInteractions(organizationMembershipService);
        }

        @Test
        @DisplayName("[AC6] ORG・会員のみ ON: 配下チームの MEMBER は適格（isInOrgDistributionAudience）")
        void 組織配下チーム会員は適格() {
            given(paymentBeneficiarySettingService.isMemberOnly(null, ORG_ID)).willReturn(true);
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, ORG_ID, "ORGANIZATION", "MEMBER")).willReturn(false);
            given(organizationMembershipService.isInOrgDistributionAudience(ORG_ID, BENEFICIARY_ID, false))
                    .willAnswer(invocation -> {
                        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                        return true;
                    });

            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                assertThat(gate.isBeneficiaryEligible(BENEFICIARY_ID, null, ORG_ID)).isTrue();
            } finally {
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }
            var checks = inOrder(paymentBeneficiarySettingService, accessControlService, organizationMembershipService);
            checks.verify(paymentBeneficiarySettingService).isMemberOnly(null, ORG_ID);
            checks.verify(accessControlService).hasRoleOrAbove(BENEFICIARY_ID, ORG_ID, "ORGANIZATION", "MEMBER");
            checks.verify(organizationMembershipService).isInOrgDistributionAudience(ORG_ID, BENEFICIARY_ID, false);
        }

        @Test
        @DisplayName("[AC6] ORG: 他組織の者（どちらにも該当しない）は PAYMENT_001")
        void 他組織は404() {
            given(paymentBeneficiarySettingService.isMemberOnly(null, ORG_ID)).willReturn(true);
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, ORG_ID, "ORGANIZATION", "MEMBER")).willReturn(false);
            given(organizationMembershipService.isInOrgDistributionAudience(ORG_ID, BENEFICIARY_ID, false)).willReturn(false);

            assertNotFound(null, ORG_ID);
        }

        @Test
        @DisplayName("スコープ未設定の不整合データは fail-closed（PAYMENT_001・所属判定を呼ばない）")
        void スコープ未設定は拒否() {
            assertNotFound(null, null);
            verifyNoInteractions(accessControlService);
            verifyNoInteractions(paymentBeneficiarySettingService);
        }
    }

    @Nested
    @DisplayName("閲覧可否（canViewAsBeneficiaryOrGuardian）")
    class ViewEligibility {

        private void viewerNotEligible() {
            given(paymentBeneficiarySettingService.isMemberOnly(TEAM_ID, null)).willReturn(true);
            given(accessControlService.hasRoleOrAbove(VIEWER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(false);
        }

        @Test
        @DisplayName("本人が適格なら true（保護者リンクは引かない）")
        void 本人適格() {
            given(paymentBeneficiarySettingService.isMemberOnly(TEAM_ID, null)).willReturn(true);
            given(accessControlService.hasRoleOrAbove(VIEWER_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);

            assertThat(gate.canViewAsBeneficiaryOrGuardian(VIEWER_ID, TEAM_ID, null)).isTrue();
            verifyNoInteractions(parentalConsentService);
            verifyNoInteractions(careLinkService);
        }

        @Test
        @DisplayName("[AC2] 本人は非所属でも、承認済み保護者として子が適格なら true")
        void 保護者は子が適格なら閲覧可() {
            viewerNotEligible();
            given(parentalConsentService.listApprovedChildUserIds(VIEWER_ID)).willReturn(List.of(BENEFICIARY_ID));
            given(careLinkService.listActiveParentWatchedRecipientIds(VIEWER_ID)).willReturn(List.of());
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);

            assertThat(gate.canViewAsBeneficiaryOrGuardian(VIEWER_ID, TEAM_ID, null)).isTrue();
        }

        @Test
        @DisplayName("[AC2] 見守りリンク（PARENT）の子が適格でも true")
        void 見守りの子が適格なら閲覧可() {
            viewerNotEligible();
            given(parentalConsentService.listApprovedChildUserIds(VIEWER_ID)).willReturn(List.of());
            given(careLinkService.listActiveParentWatchedRecipientIds(VIEWER_ID)).willReturn(List.of(BENEFICIARY_ID));
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(true);

            assertThat(gate.canViewAsBeneficiaryOrGuardian(VIEWER_ID, TEAM_ID, null)).isTrue();
        }

        @Test
        @DisplayName("[AC5] 保護者あり・子も非所属なら false")
        void 子も非所属なら閲覧不可() {
            viewerNotEligible();
            given(parentalConsentService.listApprovedChildUserIds(VIEWER_ID)).willReturn(List.of(BENEFICIARY_ID));
            given(careLinkService.listActiveParentWatchedRecipientIds(VIEWER_ID)).willReturn(List.of());
            given(accessControlService.hasRoleOrAbove(BENEFICIARY_ID, TEAM_ID, "TEAM", "MEMBER")).willReturn(false);

            assertThat(gate.canViewAsBeneficiaryOrGuardian(VIEWER_ID, TEAM_ID, null)).isFalse();
        }

        @Test
        @DisplayName("[AC3] 子も保護者リンクも無い非所属者は false")
        void 非所属で子なしは閲覧不可() {
            viewerNotEligible();
            given(parentalConsentService.listApprovedChildUserIds(VIEWER_ID)).willReturn(List.of());
            given(careLinkService.listActiveParentWatchedRecipientIds(VIEWER_ID)).willReturn(List.of());

            assertThat(gate.canViewAsBeneficiaryOrGuardian(VIEWER_ID, TEAM_ID, null)).isFalse();
        }
    }
}
