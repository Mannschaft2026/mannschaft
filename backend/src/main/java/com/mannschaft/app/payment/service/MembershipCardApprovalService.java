package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.auth.service.UserEligibilityQueryService;
import com.mannschaft.app.auth.service.UserRowLockService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.entity.MembershipCardSetupEntity;
import com.mannschaft.app.payment.entity.StripeCustomerEntity;
import com.mannschaft.app.payment.repository.MembershipCardSetupRepository;
import com.mannschaft.app.payment.repository.StripeCustomerRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.SetupIntentInfo;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** カード登録開始を本人確認に束縛し、確認済みの同じ SetupIntent からだけ既定カードを更新する。 */
@Service
public class MembershipCardApprovalService {
    private static final Duration SETUP_LIFETIME = Duration.ofMinutes(15);
    private static final String OPERATION = "MEMBERSHIP_CARD_SETUP";

    private final PaymentApprovalService approvals;
    private final StripeCustomerRepository customers;
    private final MembershipCardSetupRepository setups;
    private final PaymentMethodService paymentMethods;
    private final StripePaymentProvider stripe;
    private final UserEligibilityQueryService eligibility;
    private final UserRowLockService users;
    private final Clock clock;

    public MembershipCardApprovalService(PaymentApprovalService approvals, StripeCustomerRepository customers,
                                         MembershipCardSetupRepository setups, PaymentMethodService paymentMethods,
                                         StripePaymentProvider stripe, UserEligibilityQueryService eligibility,
                                         UserRowLockService users, @Qualifier("wallClock") Clock clock) {
        this.approvals = approvals;
        this.customers = customers;
        this.setups = setups;
        this.paymentMethods = paymentMethods;
        this.stripe = stripe;
        this.eligibility = eligibility;
        this.users = users;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public ActionBinding binding(PaymentApprovalActor actor) {
        if (!eligibility.findEligibleUserIds(List.of(actor.userId())).contains(actor.userId())) {
            throw approvalRequired();
        }
        StripeCustomerEntity customer = customers.findByUserId(actor.userId()).orElse(null);
        String currentCustomer = customer == null ? "UNREGISTERED" : customer.getStripeCustomerId();
        String currentDefault = customer == null ? "" : Objects.toString(customer.getDefaultPaymentMethod(), "");
        return new ActionBinding(actor.userId().toString(), actor.sessionHash(), OPERATION,
                "USER:" + actor.userId(), OPERATION, currentCustomer + "\n" + currentDefault);
    }

    @Transactional
    public SetupIntentInfo start(PaymentApprovalActor actor, UUID approvalId) {
        if (approvalId == null || users.lock(actor.userId()) != UserRowLockService.UserState.ACTIVE) {
            throw approvalRequired();
        }
        customers.lockByUserId(actor.userId());
        approvals.consume(approvalId, binding(actor));
        String customerId = paymentMethods.getOrCreateStripeCustomerId(actor.userId());
        StripeCustomerEntity customer = customers.findByUserId(actor.userId()).orElseThrow();
        SetupIntentInfo setup = stripe.createApprovedMembershipSetupIntent(customerId, "membership-card-" + approvalId);
        setups.save(new MembershipCardSetupEntity(approvalId, setup.setupIntentId(), actor.userId(), actor.sessionHash(),
                customerId, customer.getDefaultPaymentMethod(), clock.instant().plus(SETUP_LIFETIME)));
        return setup;
    }

    @Transactional
    public StripeCustomerEntity confirm(PaymentApprovalActor actor, String setupIntentId) {
        if (setupIntentId == null || setupIntentId.isBlank()
                || users.lock(actor.userId()) != UserRowLockService.UserState.ACTIVE) {
            throw approvalRequired();
        }
        StripeCustomerEntity customer = customers.lockByUserId(actor.userId()).orElseThrow(this::approvalRequired);
        MembershipCardSetupEntity setup = setups.lockForConfirmation(setupIntentId, actor.userId())
                .orElseThrow(this::approvalRequired);
        if (!setup.getSessionHash().equals(actor.sessionHash()) || !setup.getExpiresAt().isAfter(clock.instant())
                || !setup.getStripeCustomerId().equals(customer.getStripeCustomerId())) {
            throw approvalRequired();
        }

        if (setup.getConfirmedPaymentMethodId() != null) {
            if (!setup.getConfirmedPaymentMethodId().equals(customer.getDefaultPaymentMethod())) {
                throw approvalRequired();
            }
            return customer;
        }
        if (!Objects.equals(setup.getPreviousPaymentMethodId(), customer.getDefaultPaymentMethod())) {
            throw approvalRequired();
        }
        var completed = stripe.inspectMembershipSetupIntent(setupIntentId);
        if (!"succeeded".equals(completed.status()) || !customer.getStripeCustomerId().equals(completed.customerId())
                || completed.paymentMethodId() == null || completed.paymentMethodId().isBlank()) {
            throw approvalRequired();
        }
        stripe.setApprovedMembershipDefault(customer.getStripeCustomerId(), completed.paymentMethodId(),
                "membership-card-default-" + setup.getApprovalId());
        customer.setDefaultPaymentMethod(completed.paymentMethodId());
        setup.recordConfirmedMethod(completed.paymentMethodId());
        return customer;
    }

    private BusinessException approvalRequired() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
