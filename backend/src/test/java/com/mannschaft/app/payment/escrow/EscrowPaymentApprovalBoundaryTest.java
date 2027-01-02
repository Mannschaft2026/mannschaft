package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.recruitment.service.RecruitmentListingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class EscrowPaymentApprovalBoundaryTest {
    private static final long PAYER_ID = 7L;
    private static final long LISTING_ID = 19L;
    private static final String TITLE = "謝礼の募集";
    private static final String SESSION = "payer-session";
    private static final String INTENT_ID = "pi_escrow_approved";

    private final UUID escrowId = UUID.randomUUID();
    private final UUID accountId = UUID.randomUUID();
    private final UUID approvalId = UUID.randomUUID();
    private final TestTransactions manager = new TestTransactions();

    @Mock private EscrowTransactionRepository escrows;
    @Mock private EscrowApprovalAttemptRepository attempts;
    @Mock private ConnectAccountRepository accounts;
    @Mock private NameResolverService names;
    @Mock private RecruitmentListingService listings;
    @Mock private PaymentApprovalService approvals;
    @Mock private StripePaymentProvider stripe;
    @Spy private TransactionTemplate transaction = new TransactionTemplate(manager);
    @InjectMocks private EscrowPaymentApprovalService target;
    private EscrowPaymentApprovalService service;

    @BeforeEach
    void setUp() {
        var proxy = new ProxyFactory(target);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        interceptor.setTransactionManager(manager);
        proxy.addAdvice(interceptor);
        service = (EscrowPaymentApprovalService) proxy.getProxy();
    }

    @Test
    void 募集タイトルは予約トランザクションの外で読み同じ募集をロックしてから承認を消費する() {
        var escrow = payableEscrow(LISTING_ID);
        when(escrows.findById(escrowId)).thenReturn(Optional.of(escrow));
        when(listings.getTitleForPaymentApproval(LISTING_ID)).thenAnswer(ignored -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return TITLE;
        });
        when(escrows.findByIdForUpdate(escrowId)).thenAnswer(ignored -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return Optional.of(escrow);
        });
        when(accounts.findById(accountId)).thenReturn(Optional.of(ConnectAccountEntity.builder()
                .scopeKind(ScopeKind.USER).scopeId(11L).stripeAccountId("acct_payee")
                .payoutsEnabled(true).build()));
        org.mockito.Mockito.doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            PaymentApprovalStore.Binding binding = invocation.getArgument(1);
            assertThat(binding.contents()).endsWith(new SecretTokenVault().hash(TITLE));
            return null;
        }).when(approvals).consume(eq(approvalId), any());
        when(stripe.retrievePaymentIntentClientSecret(INTENT_ID)).thenReturn(
                new StripePaymentProvider.PaymentIntentInfo(INTENT_ID, "secret_test", "requires_action"));

        assertThat(service.reserve(escrowId, approvalId, PAYER_ID, SESSION)).isEqualTo("secret_test");
    }

    @Test
    void タイトル読取後に募集の参照先が変わると承認を消費せず拒否する() {
        when(escrows.findById(escrowId)).thenReturn(Optional.of(payableEscrow(LISTING_ID)));
        when(listings.getTitleForPaymentApproval(LISTING_ID)).thenReturn(TITLE);
        when(escrows.findByIdForUpdate(escrowId)).thenReturn(Optional.of(payableEscrow(LISTING_ID + 1)));

        assertThatThrownBy(() -> service.reserve(escrowId, approvalId, PAYER_ID, SESSION))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verifyNoInteractions(accounts, approvals, attempts, stripe);
    }

    private EscrowTransactionEntity payableEscrow(long listingId) {
        var escrow = EscrowTransactionEntity.builder().sourceKind(EscrowSourceKind.RECRUITMENT)
                .sourceId(listingId).sourceParticipantId(17L).payerScopeKind(ScopeKind.USER)
                .payerScopeId(PAYER_ID).payeeKind(ScopeKind.USER).payeeConnectAccountId(accountId)
                .faceAmount(1000L).amount(1025L).currency("JPY").applicationFeeAmount(50L)
                .captureMode(EscrowCaptureMode.MANUAL).status(EscrowStatus.PENDING_CONFIRMATION)
                .stripePaymentIntentId(INTENT_ID).build();
        escrow.setId(escrowId);
        return escrow;
    }

    private static final class TestTransactions extends AbstractPlatformTransactionManager {
        @Override protected Object doGetTransaction() { return new Object(); }
        @Override protected void doBegin(Object tx, TransactionDefinition definition) { }
        @Override protected void doCommit(DefaultTransactionStatus status) { }
        @Override protected void doRollback(DefaultTransactionStatus status) { }
    }
}
