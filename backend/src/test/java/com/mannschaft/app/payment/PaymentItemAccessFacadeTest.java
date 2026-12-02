package com.mannschaft.app.payment;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.payment.dto.BulkCheckoutRequest;
import com.mannschaft.app.payment.dto.BulkCheckoutResponse;
import com.mannschaft.app.payment.dto.BulkCheckoutResultItem;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.dto.MembershipSubscriptionResponse;
import com.mannschaft.app.payment.dto.PaymentItemResponse;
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
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@link PaymentItemAccessFacade} の単体テスト（純 Mockito・CMP-261202-0850）。
 *
 * <p>会費項目の購入（subscribe / checkout / まとめ払い）と取得（GET）の入口で、受益者がスコープ所属であることを
 * 「払い手の権原（authorizePayment）の後・副作用の前」に課すことを検証する。越境は不在と同一の
 * {@code PAYMENT_ITEM_NOT_FOUND}（PAYMENT_001）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentItemAccessFacade 単体テスト")
class PaymentItemAccessFacadeTest {

    @Mock private PaymentItemService paymentItemService;
    @Mock private PaymentAuthorizationService paymentAuthorizationService;
    @Mock private PaymentBeneficiaryEligibilityGate eligibilityGate;
    @Mock private ScopeConcealingAccessGate scopeConcealingAccessGate;
    @Mock private MemberPaymentService memberPaymentService;
    @Mock private MembershipSubscriptionService membershipSubscriptionService;
    @Mock private PayableDuesService payableDuesService;
    @Mock private PaymentMapper paymentMapper;

    @InjectMocks
    private PaymentItemAccessFacade facade;

    private static final Long ITEM_ID = 1L;
    private static final Long TEAM_ID = 50L;
    private static final Long ORG_ID = 7L;
    private static final Long BENEFICIARY = 100L;
    private static final Long PAYER = 100L;
    private static final Long OTHER_PAYER = 999L;
    private static final String KEY = "idem-key";

    private static PaymentItemEntity teamItem() {
        return PaymentItemEntity.builder().teamId(TEAM_ID).build();
    }

    private static BusinessException notFound() {
        return new BusinessException(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);
    }

    @Nested
    @DisplayName("createConnectCheckout")
    class CreateConnectCheckout {

        @Test
        @DisplayName("[AC1] 権原評価 → 受益者適格判定 → 起票の順に呼び、結果をそのまま返す")
        void 順序と委譲() {
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willReturn(teamItem());
            ConnectCheckoutResponse expected = Mockito.mock(ConnectCheckoutResponse.class);
            given(memberPaymentService.createConnectCheckout(ITEM_ID, BENEFICIARY, PAYER, KEY)).willReturn(expected);

            ConnectCheckoutResponse actual = facade.createConnectCheckout(ITEM_ID, BENEFICIARY, PAYER, KEY);

            assertThat(actual).isSameAs(expected);
            InOrder inOrder = Mockito.inOrder(paymentAuthorizationService, paymentItemService, eligibilityGate, memberPaymentService);
            inOrder.verify(paymentAuthorizationService).authorizePayment(PAYER, BENEFICIARY, ITEM_ID, false);
            inOrder.verify(paymentItemService).findByIdOrThrow(ITEM_ID);
            inOrder.verify(eligibilityGate).requireBeneficiaryEligible(BENEFICIARY, TEAM_ID, null);
            inOrder.verify(memberPaymentService).createConnectCheckout(ITEM_ID, BENEFICIARY, PAYER, KEY);
        }

        @Test
        @DisplayName("[AC3] 受益者がスコープ非所属なら PAYMENT_001 で、起票（支払い済み判定・課金）に進まない")
        void 非適格は404で起票しない() {
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willReturn(teamItem());
            Mockito.doThrow(notFound()).when(eligibilityGate).requireBeneficiaryEligible(BENEFICIARY, TEAM_ID, null);

            assertThatThrownBy(() -> facade.createConnectCheckout(ITEM_ID, BENEFICIARY, PAYER, KEY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);

            verifyNoInteractions(memberPaymentService);
        }

        @Test
        @DisplayName("[AC4/AC8] 払い手の権原が無ければ項目の存否を問わず 403・項目も受益者適格判定も呼ばない")
        void 無権原なら適格判定に進まない() {
            Mockito.doThrow(new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED))
                    .when(paymentAuthorizationService).authorizePayment(OTHER_PAYER, BENEFICIARY, ITEM_ID, false);

            assertThatThrownBy(() -> facade.createConnectCheckout(ITEM_ID, BENEFICIARY, OTHER_PAYER, KEY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED);

            // 項目の存否に依存させない: 権原欠落（403）は項目を引く前に確定する（存在オラクルを作らない）。
            verifyNoInteractions(paymentItemService);
            verifyNoInteractions(eligibilityGate);
            verifyNoInteractions(memberPaymentService);
        }

        @Test
        @DisplayName("[AC8] 権原が成立した上で項目が存在しなければ PAYMENT_001（越境と同一）")
        void 項目不在は404() {
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willThrow(notFound());

            assertThatThrownBy(() -> facade.createConnectCheckout(ITEM_ID, BENEFICIARY, PAYER, KEY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);

            verifyNoInteractions(eligibilityGate);
            verifyNoInteractions(memberPaymentService);
        }
    }

    @Nested
    @DisplayName("subscribe")
    class Subscribe {

        @Test
        @DisplayName("[AC1] 権原評価 → 受益者適格判定 → 加入の順に呼び、応答 DTO を返す")
        void 順序と委譲() {
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willReturn(teamItem());
            MembershipSubscriptionEntity entity = MembershipSubscriptionEntity.builder()
                    .paymentItemId(ITEM_ID).beneficiaryUserId(BENEFICIARY).payerUserId(PAYER).build();
            given(membershipSubscriptionService.subscribe(ITEM_ID, PAYER, BENEFICIARY, (short) 15, KEY))
                    .willReturn(entity);

            MembershipSubscriptionResponse response = facade.subscribe(ITEM_ID, PAYER, BENEFICIARY, (short) 15, KEY);

            assertThat(response.getPaymentItemId()).isEqualTo(ITEM_ID);
            assertThat(response.getBeneficiaryUserId()).isEqualTo(BENEFICIARY);
            InOrder inOrder = Mockito.inOrder(paymentAuthorizationService, paymentItemService, eligibilityGate, membershipSubscriptionService);
            inOrder.verify(paymentAuthorizationService).authorizePayment(PAYER, BENEFICIARY, ITEM_ID, false);
            inOrder.verify(paymentItemService).findByIdOrThrow(ITEM_ID);
            inOrder.verify(eligibilityGate).requireBeneficiaryEligible(BENEFICIARY, TEAM_ID, null);
            inOrder.verify(membershipSubscriptionService).subscribe(ITEM_ID, PAYER, BENEFICIARY, (short) 15, KEY);
        }

        @Test
        @DisplayName("[AC3] 受益者がスコープ非所属なら PAYMENT_001 で、加入（二重加入判定・課金・Stripe）に進まない")
        void 非適格は404で加入しない() {
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willReturn(teamItem());
            Mockito.doThrow(notFound()).when(eligibilityGate).requireBeneficiaryEligible(BENEFICIARY, TEAM_ID, null);

            assertThatThrownBy(() -> facade.subscribe(ITEM_ID, PAYER, BENEFICIARY, null, KEY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);

            verifyNoInteractions(membershipSubscriptionService);
        }

        @Test
        @DisplayName("[AC4/AC8] 払い手の権原が無ければ項目の存否を問わず 403・項目も受益者適格判定も呼ばない")
        void 無権原なら適格判定に進まない() {
            Mockito.doThrow(new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED))
                    .when(paymentAuthorizationService).authorizePayment(OTHER_PAYER, BENEFICIARY, ITEM_ID, false);

            assertThatThrownBy(() -> facade.subscribe(ITEM_ID, OTHER_PAYER, BENEFICIARY, null, KEY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED);

            // 項目の存否に依存させない: 権原欠落（403）は項目を引く前に確定する（存在オラクルを作らない）。
            verifyNoInteractions(paymentItemService);
            verifyNoInteractions(eligibilityGate);
            verifyNoInteractions(membershipSubscriptionService);
        }

        @Test
        @DisplayName("[AC8] 項目が存在しなければ PAYMENT_001（越境と同一）")
        void 項目不在は404() {
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willThrow(notFound());

            assertThatThrownBy(() -> facade.subscribe(ITEM_ID, PAYER, BENEFICIARY, null, KEY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);

            verifyNoInteractions(membershipSubscriptionService);
        }
    }

    @Nested
    @DisplayName("bulkCheckout")
    class BulkCheckout {

        private static final Long ITEM_OK = 11L;
        private static final Long ITEM_NG = 12L;
        private static final Long ITEM_ABSENT = 13L;

        @Test
        @DisplayName("[AC10] 非適格・不在の項目は ITEM_NOT_FOUND（同一）でスキップ・適格は委譲し、結果はリクエスト順")
        void 非適格と不在は同一理由で順序を保つ() {
            given(paymentItemService.findByIdOrThrow(ITEM_OK)).willReturn(teamItem());
            given(paymentItemService.findByIdOrThrow(ITEM_NG))
                    .willReturn(PaymentItemEntity.builder().organizationId(ORG_ID).build());
            given(paymentItemService.findByIdOrThrow(ITEM_ABSENT)).willThrow(notFound());
            given(eligibilityGate.isBeneficiaryEligible(BENEFICIARY, TEAM_ID, null)).willReturn(true);
            given(eligibilityGate.isBeneficiaryEligible(BENEFICIARY, null, ORG_ID)).willReturn(false);
            given(payableDuesService.bulkCheckout(eq(PAYER), any())).willReturn(new BulkCheckoutResponse(List.of(
                    BulkCheckoutResultItem.checkedOut(ITEM_OK))));

            BulkCheckoutResponse response = facade.bulkCheckout(PAYER,
                    new BulkCheckoutRequest(BENEFICIARY, List.of(ITEM_OK, ITEM_NG, ITEM_ABSENT)));

            ArgumentCaptor<BulkCheckoutRequest> captor = ArgumentCaptor.forClass(BulkCheckoutRequest.class);
            verify(payableDuesService).bulkCheckout(eq(PAYER), captor.capture());
            assertThat(captor.getValue().paymentItemIds()).containsExactly(ITEM_OK);
            assertThat(response.results()).containsExactly(
                    BulkCheckoutResultItem.checkedOut(ITEM_OK),
                    BulkCheckoutResultItem.skipped(ITEM_NG, "ITEM_NOT_FOUND"),
                    BulkCheckoutResultItem.skipped(ITEM_ABSENT, "ITEM_NOT_FOUND"));
        }

        @Test
        @DisplayName("[AC10] 結果は itemId キーで対応づける（委譲先の返却順・件数に依存しない）")
        void 結果はitemIdで対応づける() {
            Long second = 14L;
            given(paymentItemService.findByIdOrThrow(any())).willReturn(teamItem());
            given(eligibilityGate.isBeneficiaryEligible(BENEFICIARY, TEAM_ID, null)).willReturn(true);
            given(payableDuesService.bulkCheckout(eq(PAYER), any())).willReturn(new BulkCheckoutResponse(List.of(
                    BulkCheckoutResultItem.skipped(second, "ALREADY_PAID"),
                    BulkCheckoutResultItem.checkedOut(ITEM_OK))));

            BulkCheckoutResponse response = facade.bulkCheckout(PAYER,
                    new BulkCheckoutRequest(BENEFICIARY, List.of(ITEM_OK, second)));

            assertThat(response.results()).containsExactly(
                    BulkCheckoutResultItem.checkedOut(ITEM_OK),
                    BulkCheckoutResultItem.skipped(second, "ALREADY_PAID"));
        }

        @Test
        @DisplayName("[AC8] 払い手の権原が無ければ項目の存否を問わず全項目 NOT_AUTHORIZED（項目は引かない）")
        void 無権原は存否を問わず全件NOT_AUTHORIZED() {
            Mockito.doThrow(new BusinessException(MembershipBillingErrorCode.MEMBERSHIP_PAYER_NOT_AUTHORIZED))
                    .when(paymentAuthorizationService).authorizePayment(OTHER_PAYER, BENEFICIARY, ITEM_OK, false);

            BulkCheckoutResponse response = facade.bulkCheckout(OTHER_PAYER,
                    new BulkCheckoutRequest(BENEFICIARY, List.of(ITEM_OK, ITEM_ABSENT)));

            assertThat(response.results()).containsExactly(
                    BulkCheckoutResultItem.skipped(ITEM_OK, "NOT_AUTHORIZED"),
                    BulkCheckoutResultItem.skipped(ITEM_ABSENT, "NOT_AUTHORIZED"));
            verifyNoInteractions(paymentItemService);
            verify(payableDuesService, never()).bulkCheckout(any(), any());
        }

        @Test
        @DisplayName("[AC10] 全項目が非適格なら委譲せず、すべて ITEM_NOT_FOUND")
        void 全件非適格は委譲しない() {
            given(paymentItemService.findByIdOrThrow(ITEM_NG)).willReturn(teamItem());
            given(eligibilityGate.isBeneficiaryEligible(BENEFICIARY, TEAM_ID, null)).willReturn(false);

            BulkCheckoutResponse response = facade.bulkCheckout(PAYER,
                    new BulkCheckoutRequest(BENEFICIARY, List.of(ITEM_NG)));

            assertThat(response.results()).containsExactly(BulkCheckoutResultItem.skipped(ITEM_NG, "ITEM_NOT_FOUND"));
            verify(payableDuesService, never()).bulkCheckout(any(), any());
        }
    }

    @Nested
    @DisplayName("getPaymentItem（GET）")
    class GetPaymentItem {

        @Test
        @DisplayName("[AC1] ゲート通過で DTO を返し、ゲートは TEAM スコープ・不在と同一コード(PAYMENT_001)で呼ばれる")
        void 正常系() {
            PaymentItemEntity item = teamItem();
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willReturn(item);
            PaymentItemResponse dto = PaymentItemResponse.builder().id(ITEM_ID).build();
            given(paymentMapper.toPaymentItemResponse(item)).willReturn(dto);

            PaymentItemResponse actual = facade.getPaymentItem(ITEM_ID, BENEFICIARY);

            assertThat(actual).isSameAs(dto);
            // 非所属・非適格は 403 ではなく不在と同一の PAYMENT_001 に畳む（notFound も forbidden も同一コード）。
            verify(scopeConcealingAccessGate).requireOrConceal(eq(BENEFICIARY), eq(TEAM_ID), eq("TEAM"), any(),
                    eq(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND), eq(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));
        }

        @Test
        @DisplayName("[AC6] 組織項目は ORGANIZATION スコープでゲートに掛かる")
        void 組織項目() {
            PaymentItemEntity item = PaymentItemEntity.builder().organizationId(ORG_ID).build();
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willReturn(item);
            given(paymentMapper.toPaymentItemResponse(item)).willReturn(PaymentItemResponse.builder().build());

            facade.getPaymentItem(ITEM_ID, BENEFICIARY);

            verify(scopeConcealingAccessGate).requireOrConceal(eq(BENEFICIARY), eq(ORG_ID), eq("ORGANIZATION"), any(),
                    eq(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND), eq(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND));
        }

        @Test
        @DisplayName("[AC8] 項目が存在しなければ PAYMENT_001・ゲートは呼ばない")
        void 項目不在() {
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willThrow(notFound());

            assertThatThrownBy(() -> facade.getPaymentItem(ITEM_ID, BENEFICIARY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);

            verifyNoInteractions(scopeConcealingAccessGate);
        }

        @Test
        @DisplayName("[AC3] ゲートが拒否すると PAYMENT_001 が伝播し、項目は返さない")
        void 非適格はゲートが拒否() {
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willReturn(teamItem());
            Mockito.doThrow(notFound()).when(scopeConcealingAccessGate)
                    .requireOrConceal(any(), any(), anyString(), any(), any(), any());

            assertThatThrownBy(() -> facade.getPaymentItem(ITEM_ID, BENEFICIARY))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(PaymentErrorCode.PAYMENT_ITEM_NOT_FOUND);

            verifyNoInteractions(paymentMapper);
        }

        @Test
        @DisplayName("[AC2] ゲートの許可条件は「本人または保護者として子が適格」を項目のスコープで評価する")
        void 許可条件は閲覧可否判定に委譲() {
            PaymentItemEntity item = teamItem();
            given(paymentItemService.findByIdOrThrow(ITEM_ID)).willReturn(item);
            given(paymentMapper.toPaymentItemResponse(item)).willReturn(PaymentItemResponse.builder().build());
            given(eligibilityGate.canViewAsBeneficiaryOrGuardian(BENEFICIARY, TEAM_ID, null)).willReturn(true);

            facade.getPaymentItem(ITEM_ID, BENEFICIARY);

            ArgumentCaptor<BooleanSupplier> captor = ArgumentCaptor.forClass(BooleanSupplier.class);
            verify(scopeConcealingAccessGate).requireOrConceal(any(), any(), anyString(), captor.capture(), any(), any());
            assertThat(captor.getValue().getAsBoolean()).isTrue();
            verify(eligibilityGate).canViewAsBeneficiaryOrGuardian(BENEFICIARY, TEAM_ID, null);
        }
    }
}
