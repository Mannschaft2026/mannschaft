package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.FeePolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.MembershipBillingErrorCode;
import com.mannschaft.app.payment.PaymentRequestPaymentAttemptStatus;
import com.mannschaft.app.payment.PaymentRequestStatus;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.entity.PaymentRequestEntity;
import com.mannschaft.app.payment.entity.PaymentRequestPaymentAttemptEntity;
import com.mannschaft.app.payment.repository.PaymentRequestPaymentAttemptRepository;
import com.mannschaft.app.payment.repository.PaymentRequestRepository;
import com.mannschaft.app.payment.repository.PaymentRequestResumeGrantRepository;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class PaymentRequestPaymentTransactionServiceTest {

    private static final UUID REQUEST_ID = UUID.fromString("018f7f32-42a0-7cc0-8e9e-f6e9db5ee2c2");
    private static final UUID ATTEMPT_ID = UUID.fromString("018f7f32-42a0-7cc0-8e9e-f6e9db5ee2c3");
    private static final UUID PAYEE_ID = UUID.fromString("018f7f32-42a0-7cc0-8e9e-f6e9db5ee2c4");

    private static final UUID APPROVAL = UUID.fromString("018f7f32-42a0-7cc0-8e9e-f6e9db5ee2c5");
    private static final PaymentRequestApprovalService.IssuerDisplay ISSUER =
            new PaymentRequestApprovalService.IssuerDisplay(1L, "請求元組織");
    @Mock private PaymentRequestApprovalService approvalDetails;
    @Mock private PaymentApprovalService approvals;
    private final ObjectMapper mapper = new ObjectMapper();

    @Mock
    private PaymentRequestRepository paymentRequestRepository;

    @Mock
    private PaymentRequestPaymentAttemptRepository attemptRepository;
    @Mock
    private PaymentRequestResumeGrantRepository resumeGrants;

    @Mock
    private ConnectAccountRepository connectAccountRepository;

    @Mock
    private ScopeContentAccessGate access;

    @Mock
    private PaymentRequestEntity request;

    @Mock
    private PaymentRequestPaymentAttemptEntity attempt;

    @BeforeEach
    void approvalFixture() throws Exception {
        var snapshot = new ApprovedChargeSnapshot(3075L, "JPY", PAYEE_ID, "acct_123", null, false, 150L, FeePolicy.defaultPolicy(), 0L);
        var binding = new PaymentApprovalStore.Binding("7", "session", "TEAM_PAYMENT_REQUEST", "2", REQUEST_ID.toString(), 3075L, "JPY", "contents", "STRIPE_ELEMENT_ONE_TIME");
        var details = new PaymentRequestApprovalService.Details(binding, snapshot, "title", "payee", 3000L, 75L, "identity");
        org.mockito.Mockito.lenient().when(approvalDetails.details(request, 2L, REQUEST_ID, 7L, "session", ISSUER)).thenReturn(details);
        String fingerprint = "identity";
        byte[] bytes = java.security.MessageDigest.getInstance("SHA-256").digest(fingerprint.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String hash = java.util.HexFormat.of().formatHex(bytes);
        org.mockito.Mockito.lenient().when(attempt.getApprovalId()).thenReturn(APPROVAL);
        org.mockito.Mockito.lenient().when(attempt.getPayerUserId()).thenReturn(7L);
        org.mockito.Mockito.lenient().when(attempt.getApprovalSessionHash()).thenReturn("session");
        org.mockito.Mockito.lenient().when(attempt.getApprovalBindingHash()).thenReturn(hash);
        org.mockito.Mockito.lenient().when(attempt.getId()).thenReturn(ATTEMPT_ID);
        org.mockito.Mockito.lenient().when(request.getCurrentPaymentAttemptId()).thenReturn(ATTEMPT_ID);
        org.mockito.Mockito.lenient().when(attempt.getApprovedChargeSnapshot()).thenReturn(mapper.writeValueAsString(snapshot));
    }

    @Test
    void 表示名を読んだ後に発行組織が変わった請求は承認を消費しない() {
        var currentRequest = PaymentRequestEntity.builder()
                .payerScopeKind(ScopeKind.TEAM).payerScopeId(2L)
                .issuerScopeKind(ScopeKind.ORG).issuerScopeId(3L).organizationId(3L)
                .currency("JPY").faceAmount(3000).status(PaymentRequestStatus.SENT)
                .build();
        var currentApprovalDetails = new PaymentRequestApprovalService(paymentRequestRepository, attemptRepository,
                connectAccountRepository, null, access, null, null, null, approvals, mapper);

        assertThatThrownBy(() -> currentApprovalDetails.details(currentRequest, 2L, REQUEST_ID, 7L, "session", ISSUER))
                .isInstanceOfSatisfying(BusinessException.class, failure -> assertThat(failure.getErrorCode())
                        .isEqualTo(MembershipBillingErrorCode.PAYMENT_REQUEST_CONNECT_NOT_READY));

        verify(approvals, never()).consume(any(), any());
        verify(connectAccountRepository, never()).findById(any());
    }

    @Test
    void 同一IdempotencyKeyは既存attemptへ収束してStripe再作成を要求しない() {
        prepareExistingAttemptRequest();
        given(attemptRepository.findByPaymentRequestIdAndClientKeyHash(REQUEST_ID,
                "8eb943e7040b69a94bf39562088223755bff4c2e7c5fc257f1e08f870fe01d35"))
                .willReturn(Optional.of(attempt));
        given(attempt.getId()).willReturn(ATTEMPT_ID);
        given(attempt.getPayerUserId()).willReturn(7L);
        given(attempt.getStripeIdempotencyKey()).willReturn("prpay-" + ATTEMPT_ID);
        given(attempt.getStatus()).willReturn(PaymentRequestPaymentAttemptStatus.REQUIRES_ACTION);
        given(attempt.getStripePaymentIntentId()).willReturn("pi_existing");
        given(attempt.getEscrowTransactionId()).willReturn(null);

        PaymentRequestPaymentTransactionService.PreparedPayment result = service()
                .prepare(2L, REQUEST_ID, 7L, "session", "client-key", APPROVAL, ISSUER);

        assertThat(result.attemptId()).isEqualTo(ATTEMPT_ID);
        assertThat(result.attemptStatus()).isEqualTo(PaymentRequestPaymentAttemptStatus.REQUIRES_ACTION);
        verify(attemptRepository, never()).save(any());
        verify(paymentRequestRepository, never()).save(request);
    }

    @Test
    void 処理中に異なるIdempotencyKeyは新attemptを作らず拒否する() {
        prepareProcessingRequest();
        given(request.getStatus()).willReturn(PaymentRequestStatus.PROCESSING);
        given(attemptRepository.findByPaymentRequestIdAndClientKeyHash(REQUEST_ID,
                "580843d03d2216ff1a275d0991bad66e4d1af871171d929e9de604b7959f9bca"))
                .willReturn(Optional.empty());

        assertThatThrownBy(() -> service().prepare(2L, REQUEST_ID, 7L, "session", "other-key", APPROVAL, ISSUER))
                .isInstanceOf(BusinessException.class);

        verify(attemptRepository, never()).save(any());
        verify(paymentRequestRepository, never()).save(request);
    }

    @Test
    void 失敗済みattemptと同じIdempotencyKeyは再利用せず拒否する() {
        prepareAuthorizedRequest();
        given(attemptRepository.findByPaymentRequestIdAndClientKeyHash(REQUEST_ID,
                "8eb943e7040b69a94bf39562088223755bff4c2e7c5fc257f1e08f870fe01d35"))
                .willReturn(Optional.of(attempt));
        given(attempt.getStatus()).willReturn(PaymentRequestPaymentAttemptStatus.FAILED);

        assertThatThrownBy(() -> service().prepare(2L, REQUEST_ID, 7L, "session", "client-key", APPROVAL, ISSUER))
                .isInstanceOf(BusinessException.class);

        verify(attemptRepository, never()).save(any());
        verify(paymentRequestRepository, never()).save(request);
    }

    @Test
    void Stripe送信前の失敗は請求を元の状態へ戻し再承認を可能にする() {
        UUID owner = UUID.randomUUID();
        prepareDispatchFailure(owner);
        given(attempt.getPreviousStatus()).willReturn(PaymentRequestStatus.SENT);

        service().dispatchFailed(ATTEMPT_ID, owner);

        verify(attempt).closeDispatch();
        verify(attempt).fail("PRE_DISPATCH");
        verify(request).restoreAfterFailedPaymentAttempt(ATTEMPT_ID, PaymentRequestStatus.SENT);
    }

    @Test
    void Stripe送信後の結果不明は元試行のままにして新しい起票を許可しない() {
        UUID owner = UUID.randomUUID();
        prepareDispatchFailure(owner);
        given(attempt.getFirstStripeCallAt()).willReturn(java.time.Instant.now());

        service().dispatchFailed(ATTEMPT_ID, owner);

        verify(attempt).closeDispatch();
        verify(attempt, never()).fail(any());
        verify(request, never()).restoreAfterFailedPaymentAttempt(any(), any());
    }

    private void prepareDispatchFailure(UUID owner) {
        given(attemptRepository.findByIdForUpdate(ATTEMPT_ID)).willReturn(Optional.of(attempt));
        given(attempt.getDispatchOwnerId()).willReturn(owner);
        given(attempt.getStatus()).willReturn(PaymentRequestPaymentAttemptStatus.CREATING);
        given(attempt.getPaymentRequestId()).willReturn(REQUEST_ID);
        given(paymentRequestRepository.findByIdAndDeletedAtIsNullForUpdate(REQUEST_ID)).willReturn(Optional.of(request));
    }

    private void prepareExistingAttemptRequest() {
        prepareAuthorizedRequest();
        given(request.getPayeeConnectAccountId()).willReturn(PAYEE_ID);
        given(request.getId()).willReturn(REQUEST_ID);
        given(request.getOrganizationId()).willReturn(1L);
        given(request.getFaceAmount()).willReturn(3000);
        given(request.getCurrency()).willReturn("JPY");
    }

    private void prepareProcessingRequest() {
        prepareAuthorizedRequest();
        given(request.getPayeeConnectAccountId()).willReturn(PAYEE_ID);
        ConnectAccountEntity payee = ConnectAccountEntity.builder().payoutsEnabled(true).build();
        payee.setId(PAYEE_ID);
        given(connectAccountRepository.findById(PAYEE_ID)).willReturn(Optional.of(payee));
    }

    private void prepareAuthorizedRequest() {
        given(paymentRequestRepository.findByIdAndDeletedAtIsNullForUpdate(REQUEST_ID)).willReturn(Optional.of(request));
        given(request.getPayerScopeKind()).willReturn(ScopeKind.TEAM);
        given(request.getPayerScopeId()).willReturn(2L);
    }

    private PaymentRequestPaymentTransactionService service() {
        return new PaymentRequestPaymentTransactionService(
                paymentRequestRepository,
                attemptRepository,
                resumeGrants,
                connectAccountRepository,
                access, approvalDetails, approvals, mapper, java.time.Clock.systemUTC());
    }
}
