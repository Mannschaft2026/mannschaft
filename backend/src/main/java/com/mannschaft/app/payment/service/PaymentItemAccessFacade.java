package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.ScopeConcealingAccessGate;
import com.mannschaft.app.payment.PaymentMapper;
import com.mannschaft.app.payment.dto.BulkCheckoutRequest;
import com.mannschaft.app.payment.dto.BulkCheckoutResponse;
import com.mannschaft.app.payment.dto.ConnectCheckoutResponse;
import com.mannschaft.app.payment.dto.MembershipSubscriptionResponse;
import com.mannschaft.app.payment.dto.PaymentItemResponse;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 会費項目の購入・取得の入口（CMP-261202-0850）。試練（red）用のスケルトン（受益者適格を課さず素通しする）。
 * 実装は green コミットで入れる。
 */
@Service
@RequiredArgsConstructor
public class PaymentItemAccessFacade {

    private final PaymentItemService paymentItemService;
    private final PaymentAuthorizationService paymentAuthorizationService;
    private final PaymentBeneficiaryEligibilityGate eligibilityGate;
    private final ScopeConcealingAccessGate scopeConcealingAccessGate;
    private final MemberPaymentService memberPaymentService;
    private final MembershipSubscriptionService membershipSubscriptionService;
    private final PayableDuesService payableDuesService;
    private final PaymentMapper paymentMapper;

    public PaymentItemResponse getPaymentItem(Long itemId, Long userId) {
        PaymentItemEntity item = paymentItemService.findByIdOrThrow(itemId);
        return paymentMapper.toPaymentItemResponse(item);
    }

    public ConnectCheckoutResponse createConnectCheckout(Long itemId, Long beneficiaryUserId,
                                                         Long payerUserId, String idempotencyKey) {
        return memberPaymentService.createConnectCheckout(itemId, beneficiaryUserId, payerUserId, idempotencyKey);
    }

    public MembershipSubscriptionResponse subscribe(Long itemId, Long payerUserId, Long beneficiaryUserId,
                                                    Short billingAnchorDay, String idempotencyKey) {
        return MembershipSubscriptionResponse.from(membershipSubscriptionService.subscribe(
                itemId, payerUserId, beneficiaryUserId, billingAnchorDay, idempotencyKey));
    }

    public BulkCheckoutResponse bulkCheckout(Long payerUserId, BulkCheckoutRequest request) {
        return payableDuesService.bulkCheckout(payerUserId, request);
    }
}
