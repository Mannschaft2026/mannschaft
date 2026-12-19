package com.mannschaft.app.payment.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.auth.service.BillingUserQueryService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore.ActionBinding;
import com.mannschaft.app.auth.service.UserEligibilityQueryService;
import com.mannschaft.app.auth.service.UserOperationGuard;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.transaction.NonTransactionalEntryGuard;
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
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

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
    private final BillingUserQueryService billingUsers;
    private final UserOperationGuard activeUser;
    private final Clock clock;
    private final TransactionTemplate transaction;

    public MembershipCardApprovalService(PaymentApprovalService approvals, StripeCustomerRepository customers,
                                         MembershipCardSetupRepository setups, PaymentMethodService paymentMethods,
                                         StripePaymentProvider stripe, UserEligibilityQueryService eligibility,
                                         BillingUserQueryService billingUsers, UserOperationGuard activeUser,
                                         @Qualifier("wallClock") Clock clock,
                                         PlatformTransactionManager transactionManager) {
        this.approvals = approvals;
        this.customers = customers;
        this.setups = setups;
        this.paymentMethods = paymentMethods;
        this.stripe = stripe;
        this.eligibility = eligibility;
        this.billingUsers = billingUsers;
        this.activeUser = activeUser;
        this.clock = clock;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 承認用の表示情報を読み取る。カード登録の開始と確定では行ロック下で再照合する。 */
    public ActionBinding binding(PaymentApprovalActor actor) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        if (!eligibility.findEligibleUserIds(List.of(actor.userId())).contains(actor.userId())) {
            throw approvalRequired();
        }
        StripeCustomerEntity customer = customers.findByUserId(actor.userId()).orElse(null);
        return binding(actor, customerId(customer), defaultMethod(customer));
    }

    /** 承認と試行を先に確定し、外部応答や確定処理が失敗しても元試行のキーで再送する。 */
    public SetupIntentInfo start(PaymentApprovalActor actor, UUID approvalId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        if (approvalId == null) throw approvalRequired();
        return withActiveUser(actor, () -> {
            Optional<String> email = billingUsers.resolveEmailForStripeCustomer(actor.userId());
            transaction.executeWithoutResult(status -> reserve(actor, approvalId));
            return transaction.execute(status -> issue(actor, approvalId, email));
        });
    }

    private void reserve(PaymentApprovalActor actor, UUID approvalId) {
        setups.deleteExpiredForUser(actor.userId(), clock.instant());
        var existing = setups.lockByApprovalId(approvalId, actor.userId());
        if (existing.isPresent()) {
            requireSameSession(actor, existing.get());
            return;
        }
        StripeCustomerEntity customer = customers.lockByUserId(actor.userId()).orElse(null);
        String customerId = customerId(customer);
        String defaultMethod = defaultMethod(customer);
        approvals.consume(approvalId, binding(actor, customerId, defaultMethod));
        setups.save(new MembershipCardSetupEntity(approvalId, actor.userId(), actor.sessionHash(),
                customerId, defaultMethod, clock.instant().plus(SETUP_LIFETIME)));
    }

    private SetupIntentInfo issue(PaymentApprovalActor actor, UUID approvalId, Optional<String> email) {
        MembershipCardSetupEntity setup = setups.lockByApprovalId(approvalId, actor.userId())
                .orElseThrow(this::approvalRequired);
        requireSameSession(actor, setup);
        approvals.requireConsumed(approvalId, binding(actor, setup.getRequestedCustomerId(),
                setup.getPreviousPaymentMethodId()));
        StripeCustomerEntity existingCustomer = customers.lockByUserId(actor.userId()).orElse(null);
        String expectedCustomer = setup.getStripeCustomerId() == null
                ? setup.getRequestedCustomerId() : setup.getStripeCustomerId();
        if ((expectedCustomer != null && !expectedCustomer.equals(customerId(existingCustomer)))
                || (setup.getCustomerRecordId() != null
                    && (existingCustomer == null || !setup.getCustomerRecordId().equals(existingCustomer.getId())))
                || !Objects.equals(setup.getPreviousPaymentMethodId(), defaultMethod(existingCustomer))) {
            throw approvalRequired();
        }
        StripeCustomerEntity customer = paymentMethods.getOrCreateApprovedCustomer(actor.userId(), email);
        SetupIntentInfo response = stripe.createApprovedMembershipSetupIntent(customer.getStripeCustomerId(),
                "membership-card-" + approvalId);
        if (setup.getSetupIntentId() != null && !setup.getSetupIntentId().equals(response.setupIntentId())) {
            throw approvalRequired();
        }
        setup.recordSetup(customer, response.setupIntentId());
        return response;
    }

    private void requireSameSession(PaymentApprovalActor actor, MembershipCardSetupEntity setup) {
        if (!setup.getSessionHash().equals(actor.sessionHash()) || !setup.getExpiresAt().isAfter(clock.instant())) {
            throw approvalRequired();
        }
    }

    private ActionBinding binding(PaymentApprovalActor actor, String customerId, String paymentMethodId) {
        String currentCustomer = Objects.toString(customerId, "UNREGISTERED");
        String currentMethod = Objects.toString(paymentMethodId, "");
        return new ActionBinding(actor.userId().toString(), actor.sessionHash(), OPERATION,
                "USER:" + actor.userId(), OPERATION, currentCustomer + "\n" + currentMethod);
    }

    private String customerId(StripeCustomerEntity customer) {
        return customer == null ? null : customer.getStripeCustomerId();
    }

    private String defaultMethod(StripeCustomerEntity customer) {
        return customer == null ? null : customer.getDefaultPaymentMethod();
    }

    public String confirm(PaymentApprovalActor actor, String setupIntentId) {
        NonTransactionalEntryGuard.assertNoActiveTransaction();
        if (setupIntentId == null || setupIntentId.isBlank()) throw approvalRequired();
        return withActiveUser(actor,
                () -> transaction.execute(status -> confirmInPaymentTransaction(actor, setupIntentId)));
    }

    private <T> T withActiveUser(PaymentApprovalActor actor, Supplier<T> action) {
        try {
            // auth は決済側の独立した更新が確定するまで、退会と共通の users 行ロックを保持する。
            return activeUser.withActiveUser(actor.userId(), action);
        } catch (BusinessException failure) {
            if (failure.getErrorCode() == UserOperationErrorCode.NOT_ALLOWED) throw approvalRequired();
            throw failure;
        }
    }

    private String confirmInPaymentTransaction(PaymentApprovalActor actor, String setupIntentId) {
        StripeCustomerEntity customer = customers.lockByUserId(actor.userId()).orElseThrow(this::approvalRequired);
        MembershipCardSetupEntity setup = setups.lockForConfirmation(setupIntentId, actor.userId())
                .orElseThrow(this::approvalRequired);
        requireSameSession(actor, setup);
        if (!customer.getId().equals(setup.getCustomerRecordId())
                || !customer.getStripeCustomerId().equals(setup.getStripeCustomerId())) {
            throw approvalRequired();
        }

        if (setup.getConfirmedPaymentMethodId() != null) {
            if (!setup.getConfirmedPaymentMethodId().equals(customer.getDefaultPaymentMethod())) {
                throw approvalRequired();
            }
            return customer.getDefaultPaymentMethod();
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
        return completed.paymentMethodId();
    }

    private BusinessException approvalRequired() {
        return new BusinessException(PaymentApprovalErrorCode.REQUIRED);
    }
}
