package com.mannschaft.app.payment.event;

import com.mannschaft.app.auth.UserConstants;
import com.mannschaft.app.gdpr.event.AccountPurgedEvent;
import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.escrow.EscrowRefundWithdrawalPrivacyService;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.service.MemberRefundWithdrawalPrivacyService;
import com.mannschaft.app.payment.service.PaymentApprovalWithdrawalPrivacyService;
import com.mannschaft.app.payment.service.PaymentWithdrawalCleanupService;
import com.mannschaft.app.tournament.fee.TournamentTeamFeeWithdrawalPrivacyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentPurgeEventListener 単体テスト")
class PaymentPurgeEventListenerTest {

    @Mock
    private MemberPaymentRepository memberPaymentRepository;

    @Mock
    private StripeCustomerRepository stripeCustomerRepository;

    @Mock
    private AccountPurgeCompletionService completion;

    @Mock
    private MemberRefundWithdrawalPrivacyService refundPrivacy;

    @Mock
    private EscrowRefundWithdrawalPrivacyService escrowRefundPrivacy;

    @Mock
    private PaymentApprovalWithdrawalPrivacyService approvalPrivacy;

    @Mock
    private TournamentTeamFeeWithdrawalPrivacyService tournamentPrivacy;

    @InjectMocks
    private PaymentWithdrawalCleanupService cleanup;

    private PaymentPurgeEventListener listener;

    @BeforeEach
    void registerListener() {
        listener = new PaymentPurgeEventListener(cleanup, completion, tournamentPrivacy, approvalPrivacy);
    }

    private static final Long USER_ID = 100L;

    @Test
    void 承認消去を再試行して未完了なら退会完了にしない() {
        willThrow(new RuntimeException("DB error")).given(tournamentPrivacy).clearForWithdrawal(USER_ID);

        listener.on(new AccountPurgedEvent(USER_ID, "hash"));

        verify(approvalPrivacy).clearForWithdrawal(USER_ID);
        verify(tournamentPrivacy).clearForWithdrawal(USER_ID);
        verify(memberPaymentRepository).anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID);
        verify(completion, never()).markDomainSuccess(USER_ID, "payment");
    }


    @Test
    void エスクロー側だけ未確定の退会処理も非同期照合を要求する() {
        given(escrowRefundPrivacy.hasUnresolvedRefunds(USER_ID)).willReturn(true);

        assertThat(listener.hasUnresolvedRefunds(USER_ID)).isTrue();
    }

    @Test
    @DisplayName("正常系: センチネル差替と Stripe 顧客削除が両方呼ばれる")
    void 正常_両操作呼ばれる() {
        StripeCustomerEntity stripeCustomer = StripeCustomerEntity.builder()
                .id(1L)
                .userId(USER_ID)
                .stripeCustomerId("cus_test_123")
                .build();
        given(memberPaymentRepository.anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID))
                .willReturn(3);
        given(stripeCustomerRepository.findByUserId(USER_ID))
                .willReturn(Optional.of(stripeCustomer));

        listener.on(new AccountPurgedEvent(USER_ID, "hash"));

        verify(memberPaymentRepository).anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID);
        verify(stripeCustomerRepository).findByUserId(USER_ID);
        verify(stripeCustomerRepository).delete(stripeCustomer);
    }

    @Test
    @DisplayName("正常系: センチネル対象 0 件 + Stripe 顧客不在でも例外なく完了する")
    void 正常_両方0件() {
        given(memberPaymentRepository.anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID))
                .willReturn(0);
        given(stripeCustomerRepository.findByUserId(USER_ID))
                .willReturn(Optional.empty());

        listener.on(new AccountPurgedEvent(USER_ID, "hash"));

        verify(memberPaymentRepository).anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID);
        verify(stripeCustomerRepository).findByUserId(USER_ID);
        verify(stripeCustomerRepository, never()).delete(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("異常系: センチネル差替が失敗しても Stripe 顧客削除は継続実行され例外伝播しない")
    void 異常_センチネル失敗_Stripe削除継続() {
        StripeCustomerEntity stripeCustomer = StripeCustomerEntity.builder()
                .id(1L)
                .userId(USER_ID)
                .stripeCustomerId("cus_test_123")
                .build();
        willThrow(new RuntimeException("DB error"))
                .given(memberPaymentRepository).anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID);
        given(stripeCustomerRepository.findByUserId(USER_ID))
                .willReturn(Optional.of(stripeCustomer));

        assertThatCode(() -> listener.on(new AccountPurgedEvent(USER_ID, "hash")))
                .doesNotThrowAnyException();

        verify(memberPaymentRepository).anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID);
        verify(stripeCustomerRepository).findByUserId(USER_ID);
        verify(stripeCustomerRepository).delete(stripeCustomer);
    }

    @Test
    @DisplayName("異常系: Stripe 顧客 findByUserId が空の場合 delete は呼ばれない")
    void 異常_Stripe顧客不在_delete未呼出() {
        given(memberPaymentRepository.anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID))
                .willReturn(5);
        given(stripeCustomerRepository.findByUserId(USER_ID))
                .willReturn(Optional.empty());

        listener.on(new AccountPurgedEvent(USER_ID, "hash"));

        verify(stripeCustomerRepository).findByUserId(USER_ID);
        verify(stripeCustomerRepository, never()).delete(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void 結果不明の返金があると削除処理を再試行対象に残す() {
        given(refundPrivacy.clearResolvedForWithdrawal(USER_ID)).willReturn(false);

        listener.on(new AccountPurgedEvent(USER_ID, "hash"));
        assertThat(listener.retryPurge(USER_ID)).isFalse();

        verify(completion, never()).markDomainSuccess(USER_ID, "payment");
        verify(refundPrivacy, org.mockito.Mockito.times(2)).clearResolvedForWithdrawal(USER_ID);
    }

    @Test
    void 返金照合が完了していれば退会の再試行を完了できる() {
        given(refundPrivacy.clearResolvedForWithdrawal(USER_ID)).willReturn(true);
        given(escrowRefundPrivacy.clearForWithdrawal(USER_ID)).willReturn(true);

        assertThat(listener.retryPurge(USER_ID)).isTrue();
        listener.on(new AccountPurgedEvent(USER_ID, "hash"));

        verify(completion).markDomainSuccess(USER_ID, "payment");
    }

    @Test
    void エスクロー返金を先に照合し未確定なら他の消去後も完了にしない() {
        given(refundPrivacy.clearResolvedForWithdrawal(USER_ID)).willReturn(true);

        listener.on(new AccountPurgedEvent(USER_ID, "hash"));

        var order = inOrder(escrowRefundPrivacy, memberPaymentRepository, stripeCustomerRepository, refundPrivacy);
        order.verify(escrowRefundPrivacy).clearForWithdrawal(USER_ID);
        order.verify(memberPaymentRepository).anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID);
        order.verify(stripeCustomerRepository).findByUserId(USER_ID);
        order.verify(refundPrivacy).clearResolvedForWithdrawal(USER_ID);
        verify(completion, never()).markDomainSuccess(USER_ID, "payment");
    }

    @Test
    void エスクロー照合に失敗しても他の消去は続行する() {
        given(escrowRefundPrivacy.clearForWithdrawal(USER_ID)).willThrow(new IllegalStateException("DB error"));
        given(refundPrivacy.clearResolvedForWithdrawal(USER_ID)).willReturn(true);

        assertThat(listener.retryPurge(USER_ID)).isFalse();

        verify(memberPaymentRepository).anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID);
        verify(stripeCustomerRepository).findByUserId(USER_ID);
        verify(refundPrivacy).clearResolvedForWithdrawal(USER_ID);
    }

    @Test
    @DisplayName("異常系: Stripe 顧客削除中の例外も伝播しない（センチネル化成功後に Stripe 削除が失敗するケース）")
    void 異常_Stripe削除失敗_例外伝播なし() {
        StripeCustomerEntity stripeCustomer = StripeCustomerEntity.builder()
                .id(1L)
                .userId(USER_ID)
                .stripeCustomerId("cus_test_123")
                .build();
        given(memberPaymentRepository.anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID))
                .willReturn(2);
        given(stripeCustomerRepository.findByUserId(USER_ID))
                .willReturn(Optional.of(stripeCustomer));
        willThrow(new RuntimeException("Stripe DB error"))
                .given(stripeCustomerRepository).delete(stripeCustomer);

        assertThatCode(() -> listener.on(new AccountPurgedEvent(USER_ID, "hash")))
                .doesNotThrowAnyException();

        verify(memberPaymentRepository).anonymizeUserId(USER_ID, UserConstants.SENTINEL_USER_ID);
        verify(stripeCustomerRepository).delete(stripeCustomer);
    }
}
