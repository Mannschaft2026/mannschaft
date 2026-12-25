package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 大会チーム決済から決済記録を操作するための境界。 */
@Service
@RequiredArgsConstructor
public class TeamHostedPaymentFacade {
    private final MemberPaymentRepository payments;
    private final StripeCustomerRepository customers;
    private final StripePaymentProvider stripe;
    public record Payment(Long id, Long userId, PaymentStatus status) { }
    public boolean hasBlockingPayment(Long team, Long item) {
        return payments.existsValidPaidPaymentByTeamRepresentative(team, item)
                || payments.countPendingByTeamRepresentative(team, item) > 0;
    }
    public Long createPending(Long user, Long item, BigDecimal amount) {
        return payments.saveAndFlush(MemberPaymentEntity.builder().userId(user).paymentItemId(item)
                .amountPaid(amount).currency("JPY").paymentMethod(PaymentMethod.STRIPE)
                .status(PaymentStatus.PENDING).payerUserId(user).build()).getId();
    }
    public Payment find(Long id) {
        return payments.findById(id).map(p -> new Payment(p.getId(), p.getUserId(), p.getStatus())).orElse(null);
    }
    public boolean hasValidPaid(Long user, Long item) { return payments.existsValidPaidPayment(user, item); }
    public void cancelPending(Long id) {
        var p = payments.findById(id).orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        if (p.getStatus() != PaymentStatus.PENDING) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        p.markAsCancelled(); payments.saveAndFlush(p);
    }
    public void recordSession(Long id, Long item, String session) {
        var p = payments.findByIdAndPaymentItemId(id, item).orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        if (p.getStripeCheckoutSessionId() != null && !p.getStripeCheckoutSessionId().equals(session))
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        p.setStripeCheckoutSessionId(session); payments.saveAndFlush(p);
    }
    public void expireSession(Long id, String session) {
        var p = payments.findByStripeCheckoutSessionId(session).filter(x -> x.getId().equals(id))
                .orElseThrow(() -> new BusinessException(PaymentApprovalErrorCode.REQUIRED));
        if (p.getStatus() != PaymentStatus.PENDING) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        p.markAsCancelled(); payments.saveAndFlush(p);
    }
    public String customer(Long user) {
        return customers.findByUserId(user).map(StripeCustomerEntity::getStripeCustomerId).orElseGet(() -> {
            String id = stripe.createCustomer("user@example.com", user);
            return customers.saveAndFlush(StripeCustomerEntity.builder().userId(user).stripeCustomerId(id).build()).getStripeCustomerId();
        });
    }
    public String status(Long id) {
        Payment p = find(id);
        if (p == null) throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        return p.status().name();
    }
}
