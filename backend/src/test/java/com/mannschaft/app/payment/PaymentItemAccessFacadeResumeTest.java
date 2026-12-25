package com.mannschaft.app.payment;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.dto.MembershipSubscriptionResponse;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.service.MemberPaymentService;
import com.mannschaft.app.payment.service.MembershipSubscriptionService;
import com.mannschaft.app.payment.service.PayableDuesService;
import com.mannschaft.app.payment.service.PaymentAuthorizationService;
import com.mannschaft.app.payment.service.PaymentBeneficiaryEligibilityGate;
import com.mannschaft.app.payment.service.PaymentItemAccessFacade;
import com.mannschaft.app.payment.service.PaymentItemService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static com.mannschaft.app.auth.service.UserOperationAdmission.ConnectionBudget.THREE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * CMP-261203-1520 AC9: スキップ解除（resume）のゲート順序の単体テスト（純 Mockito）。
 *
 * <p>順序は 契約の存在・所有権（404 SUBSCRIPTION_NOT_FOUND。不在と無権原は同一・CMP-261203-2306）→ 項目の存在＋受益者適格（404 PAYMENT_001・不在と同一）→
 * ACTIVE 以外（409 NOT_ACTIVE）→ 期末解約の予約中（409 ENDING_AT_PERIOD_END）。後段の検査が前段の拒否を
 * 追い越さないこと（とくに非適格が状態の 409 より先に 404 で返ること）を固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentItemAccessFacade.resume ゲート順序 単体テスト（CMP-261203-1520）")
class PaymentItemAccessFacadeResumeTest {

    @Mock private PaymentItemService paymentItemService;
    @Mock private PaymentAuthorizationService paymentAuthorizationService;
    @Mock private PaymentBeneficiaryEligibilityGate eligibilityGate;
    @Mock private ScopeConcealingAccessGate scopeConcealingAccessGate;
    @Mock private MemberPaymentService memberPaymentService;
    @Mock private MembershipSubscriptionService membershipSubscriptionService;
    @Mock private PayableDuesService payableDuesService;
    @Mock private PaymentMapper paymentMapper;
    @Mock private UserOperationGuard activeUsers;

    @InjectMocks
    private PaymentItemAccessFacade facade;

    private static final UUID SUB_ID = UUID.fromString("019607a0-0000-7000-8000-0000000000dd");
    private static final Long ITEM_ID = 77L;
    private static final Long TEAM_ID = 50L;
    private static final Long BENEFICIARY = 100L;
    private static final Long PAYER = 100L;

    private static MembershipSubscriptionService.OwnedSubscriptionView subscription(
            MembershipSubscriptionStatus status, boolean cancelAtPeriodEnd) {
        return new MembershipSubscriptionService.OwnedSubscriptionView(
                SUB_ID, ITEM_ID, BENEFICIARY, PAYER, status, cancelAtPeriodEnd, LocalDate.of(2026, 12, 31));
    }

    private static MembershipSubscriptionEntity resumedEntity() {
        MembershipSubscriptionEntity sub = MembershipSubscriptionEntity.builder()
                .paymentItemId(ITEM_ID)
                .beneficiaryUserId(BENEFICIARY)
                .payerUserId(PAYER)
                .scopeKind(ScopeKind.TEAM)
                .scopeId(TEAM_ID)
                .payeeConnectAccountId(UUID.randomUUID())
                .billingInterval(BillingInterval.MONTHLY)
                .status(MembershipSubscriptionStatus.ACTIVE)
                .faceAmount(3_000)
                .cancelAtPeriodEnd(false)
                .build();
        sub.setId(SUB_ID);
        return sub;
    }

    private void givenOwned(MembershipSubscriptionService.OwnedSubscriptionView sub) {
        when(membershipSubscriptionService.findOwnedOrThrow(SUB_ID, PAYER)).thenReturn(sub);
    }

    private void givenItemAndEligible() {
        when(paymentItemService.findByIdOrThrow(ITEM_ID))
                .thenReturn(PaymentItemEntity.builder().teamId(TEAM_ID).build());
    }

    @Test
    void 承認時と払い手が変わった場合はユーザーをロックしない() {
        givenOwned(subscription(MembershipSubscriptionStatus.ACTIVE, false));
        givenItemAndEligible();
        var expected = new MembershipSubscriptionService.ResumeTerms(
                SUB_ID, ITEM_ID, BENEFICIARY, 123L, ScopeKind.TEAM, TEAM_ID, UUID.randomUUID(), "月会費", null, null);

        assertThatThrownBy(() -> facade.resumeApproved(SUB_ID, PAYER, expected, "resume"))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));
        verifyNoInteractions(activeUsers);
    }

    @Test
    void 認可済みの操作者と払い手と受益者を照合して現役でなければ承認を拒む() {
        Long actor = 300L;
        Long payer = 200L;
        when(membershipSubscriptionService.findOwnedOrThrow(SUB_ID, actor))
                .thenReturn(new MembershipSubscriptionService.OwnedSubscriptionView(SUB_ID, ITEM_ID, BENEFICIARY, payer,
                        MembershipSubscriptionStatus.ACTIVE, false, null));
        givenItemAndEligible();
        when(activeUsers.withActiveUsers(Mockito.eq(List.of(actor, payer, BENEFICIARY)), Mockito.eq(THREE), Mockito.any()))
                .thenThrow(new BusinessException(UserOperationErrorCode.NOT_ALLOWED));
        var expected = new MembershipSubscriptionService.ResumeTerms(
                SUB_ID, ITEM_ID, BENEFICIARY, payer, ScopeKind.TEAM, TEAM_ID, UUID.randomUUID(), "月会費", null, null);

        assertThatThrownBy(() -> facade.resumeApproved(SUB_ID, actor, expected, "resume"))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
    }

    @Test
    @DisplayName("契約が存在しなければ 404 SUBSCRIPTION_NOT_FOUND（受益者適格・項目には触れない）")
    void 契約不在は404() {
        when(membershipSubscriptionService.findOwnedOrThrow(SUB_ID, PAYER))
                .thenThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        assertThatThrownBy(() -> facade.resume(SUB_ID, PAYER))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        verifyNoInteractions(eligibilityGate, paymentItemService);
        verify(membershipSubscriptionService, never()).resume(Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("所有者でなければ不在と同じ 404 SUBSCRIPTION_NOT_FOUND（受益者適格の判定より前・所属の有無も契約の実在も探れない）")
    void 所有者でなければ不在と同じ404() {
        when(membershipSubscriptionService.findOwnedOrThrow(SUB_ID, PAYER))
                .thenThrow(new BusinessException(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        assertThatThrownBy(() -> facade.resume(SUB_ID, PAYER))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_FOUND));

        verifyNoInteractions(eligibilityGate, paymentItemService);
        verify(membershipSubscriptionService, never()).resume(Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("受益者が非適格なら、契約の状態にかかわらず 404 PAYMENT_001（不在と同一）。状態の 409 に追い越されない")
    void 非適格は状態より先に404() {
        // 契約は CANCELLED（本来なら NOT_ACTIVE の 409）。それでも適格判定が先に評価されて 404 になる。
        givenOwned(subscription(MembershipSubscriptionStatus.CANCELLED, false));
        givenItemAndEligible();
        doThrow(new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND))
                .when(eligibilityGate).requireBeneficiaryEligible(BENEFICIARY, TEAM_ID, null);

        assertThatThrownBy(() -> facade.resume(SUB_ID, PAYER))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));

        verify(membershipSubscriptionService, never()).resume(Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("項目が存在しない場合も 404 PAYMENT_001（非適格と同一）")
    void 項目不在は404() {
        givenOwned(subscription(MembershipSubscriptionStatus.ACTIVE, false));
        when(paymentItemService.findByIdOrThrow(ITEM_ID))
                .thenThrow(new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));

        assertThatThrownBy(() -> facade.resume(SUB_ID, PAYER))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));

        verify(membershipSubscriptionService, never()).resume(Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("適格でも ACTIVE 以外（PAST_DUE）は 409 SUBSCRIPTION_NOT_ACTIVE")
    void ACTIVE以外は409() {
        givenOwned(subscription(MembershipSubscriptionStatus.PAST_DUE, false));
        givenItemAndEligible();

        assertThatThrownBy(() -> facade.resume(SUB_ID, PAYER))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode()).isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_NOT_ACTIVE));

        verify(membershipSubscriptionService, never()).resume(Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("期末解約の予約中は、スキップ中でも 409 SUBSCRIPTION_ENDING_AT_PERIOD_END（全件拒否）")
    void 予約中は409() {
        givenOwned(subscription(MembershipSubscriptionStatus.ACTIVE, true));
        givenItemAndEligible();

        assertThatThrownBy(() -> facade.resume(SUB_ID, PAYER))
                .isInstanceOfSatisfying(BusinessException.class, e ->
                        assertThat(e.getErrorCode())
                                .isEqualTo(MembershipBillingErrorCode.SUBSCRIPTION_ENDING_AT_PERIOD_END));

        verify(membershipSubscriptionService, never()).resume(Mockito.any(), Mockito.any());
    }

    @Test
    @DisplayName("すべて通れば委譲し、所有確認→項目→適格の順に評価する")
    void 通れば委譲する() {
        givenOwned(subscription(MembershipSubscriptionStatus.ACTIVE, false));
        givenItemAndEligible();
        MembershipSubscriptionEntity resumed = resumedEntity();
        when(membershipSubscriptionService.resume(SUB_ID, PAYER)).thenReturn(resumed);

        MembershipSubscriptionResponse response = facade.resume(SUB_ID, PAYER);

        assertThat(response.getId()).isEqualTo(SUB_ID);
        InOrder inOrder = Mockito.inOrder(membershipSubscriptionService, paymentItemService, eligibilityGate);
        inOrder.verify(membershipSubscriptionService).findOwnedOrThrow(SUB_ID, PAYER);
        inOrder.verify(paymentItemService).findByIdOrThrow(ITEM_ID);
        inOrder.verify(eligibilityGate).requireBeneficiaryEligible(BENEFICIARY, TEAM_ID, null);
        inOrder.verify(membershipSubscriptionService).resume(SUB_ID, PAYER);
    }
}
