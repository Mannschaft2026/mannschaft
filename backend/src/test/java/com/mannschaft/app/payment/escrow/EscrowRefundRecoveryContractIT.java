package com.mannschaft.app.payment.escrow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.util.SessionHashUtil;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.connect.ConnectAccountEntity;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.testcontainers.containers.GenericContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 送信正本のない旧試行は再ログイン後も推測復旧せず、Stripe への新規送信を行わない。 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EscrowRefundRecoveryContractIT extends AbstractMySqlIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService tokens;
    @Autowired private PaymentApprovalStore approvals;
    @Autowired private EscrowRefundApprovalService approvalFlow;
    @Autowired private EscrowRefundRecoveryService recovery;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private EscrowTransactionRepository escrows;
    @Autowired private ConnectAccountRepository accounts;
    @Autowired private EscrowRefundAttemptRepository attempts;
    @Autowired private RefundRepository refunds;
    @Autowired private LedgerEntryRepository ledger;
    @Autowired private EscrowRefundWithdrawalReconciliationService reconciliation;
    @Autowired private EscrowRefundWithdrawalPrivacyService privacy;
    @MockitoBean private StripePaymentProvider stripe;
    @PersistenceContext private EntityManager em;
    private Long orgId;
    private Long adminId;
    private UUID escrowId;
    private UUID accountId;
    private String email;
    private String orgName;

    @BeforeEach
    void seed() {
        String nonce = UUID.randomUUID().toString();
        email = "refund-" + nonce + "@example.com";
        orgName = "refund-" + nonce;
        transactions.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, supporter_enabled, version, slug, created_at, updated_at) VALUES (?, 'OTHER', 'PUBLIC', 'NONE', 1, 0, ?, NOW(), NOW())", orgName, "s-" + nonce.substring(0, 8));
            orgId = jdbc.queryForObject("SELECT id FROM organizations WHERE name = ?", Long.class, orgName);
            var emailColumns = MembershipTestHelper.userEmailColumns(jdbc, email);
            jdbc.update("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) VALUES (?, ?, 'A', 'B', 'A B', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())", emailColumns.ciphertext(), emailColumns.lookup());
            adminId = jdbc.queryForObject("SELECT id FROM users WHERE email_lookup = ?", Long.class, emailColumns.lookup());
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, orgId);
            var account = accounts.saveAndFlush(ConnectAccountEntity.builder().scopeKind(ScopeKind.ORG).scopeId(orgId)
                    .organizationId(orgId).stripeAccountId("acct_test_" + nonce.substring(0, 8)).payoutsEnabled(true).build());
            accountId = account.getId();
            escrowId = escrows.saveAndFlush(EscrowTransactionEntity.builder()
                    .sourceKind(EscrowSourceKind.RECRUITMENT).sourceId(100L).sourceParticipantId(200L)
                    .captureMode(EscrowCaptureMode.MANUAL).payerScopeKind(ScopeKind.USER).payerScopeId(999L)
                    .payeeKind(ScopeKind.ORG).payeeConnectAccountId(accountId).organizationId(orgId)
                    .faceAmount(1000L).amount(1025L).applicationFeeAmount(50L).currency("JPY")
                    .feePolicyKey("DEFAULT").status(EscrowStatus.CAPTURED).stripePaymentIntentId("pi_test_" + nonce.substring(0, 8)).build()).getId();
            em.flush();
        });
    }

    @AfterEach
    void cleanup() {
        if (escrowId == null) return;
        transactions.executeWithoutResult(status -> {
            byte[] escrowBytes = uuidBytes(escrowId);
            jdbc.update("DELETE FROM escrow_refund_reauthorizations WHERE escrow_refund_attempt_id IN "
                    + "(SELECT id FROM escrow_refund_attempts WHERE escrow_id = ?)", escrowBytes);
            jdbc.update("DELETE FROM escrow_refund_attempts WHERE escrow_id = ?", escrowBytes);
            jdbc.update("DELETE FROM ledger_entries WHERE escrow_transaction_id = ?", escrowBytes);
            jdbc.update("DELETE FROM refunds WHERE escrow_transaction_id = ?", escrowBytes);
            jdbc.update("DELETE FROM escrow_transactions WHERE id = ?", escrowBytes);
            jdbc.update("DELETE FROM connect_accounts WHERE id = ?", uuidBytes(accountId));
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", adminId);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", adminId);
            jdbc.update("DELETE FROM users WHERE id = ?", adminId);
            jdbc.update("DELETE FROM organizations WHERE id = ?", orgId);
        });
    }

    private byte[] uuidBytes(UUID id) {
        return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
    }

    @Test
    void 管理者再照合は管理権限を失った元の担当者の返金を読取だけで確定する() {
        String paymentIntent = escrows.findById(escrowId).orElseThrow().getStripePaymentIntentId();
        String refundId = "re_" + UUID.randomUUID().toString().substring(0, 8);
        UUID attemptId = transactions.execute(tx -> {
            var attempt = attempts.saveAndFlush(EscrowRefundAttempt.builder().approvalId(UUID.randomUUID())
                    .escrowId(escrowId).actorUserId(adminId).sessionHash("old-session").bindingHash("a".repeat(64))
                    .identityHash("b".repeat(64)).operation("REFUND").currency("JPY").stripeRefundAmount(100L)
                    .settlementAmount(100L).stripeRefundedBefore(0L).refundSequence(1).dispatchStartedAt(Instant.now())
                    .stripePaymentIntentId(paymentIntent).stripeChargeId("ch_same").stripeTransferId("tr_same")
                    .feeBearer(FeeBearer.PAYER).status(EscrowRefundAttempt.Status.COMPLETED).build());
            refunds.saveAndFlush(RefundEntity.builder().escrowRefundAttemptId(attempt.getId()).escrowTransactionId(escrowId)
                    .refundedByUserId(adminId).stripeRefundId(refundId).amount(100L).currency("JPY")
                    .reason("requested_by_customer").status(RefundStatus.PENDING).build());
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", adminId);
            return attempt.getId();
        });
        var metadata = EscrowRefundRecoveryService.stripeEvidenceMetadata(attempts.findById(attemptId).orElseThrow());
        when(stripe.retrieveEscrowRefund(refundId)).thenReturn(new StripePaymentProvider.EscrowRefundDetails(
                refundId, "succeeded", paymentIntent, "ch_same", 100L, "jpy", null, metadata));
        when(stripe.retrieveRefundableCharge(paymentIntent)).thenReturn(new StripePaymentProvider.RefundableCharge(
                paymentIntent, "ch_same", 1025L, 100L, "jpy", "tr_same"));
        when(stripe.findEscrowReversal("tr_same", attemptId.toString())).thenReturn(Optional.of(
                new StripePaymentProvider.EscrowReversalDetails("trr_same", "tr_same", 100L, "jpy", metadata)));

        assertThat(privacy.hasUnresolvedRefunds(adminId)).isTrue();
        reconciliation.reconcileForWithdrawal(adminId);
        assertThat(privacy.clearForWithdrawal(adminId)).isTrue();

        assertThat(refunds.findByEscrowRefundAttemptId(attemptId)).get()
                .extracting(RefundEntity::getStatus, RefundEntity::getRefundedByUserId)
                .containsExactly(RefundStatus.SUCCEEDED, adminId);
        assertThat(attempts.findById(attemptId).orElseThrow().getSessionHash()).isNull();
        assertThat(escrows.findById(escrowId).orElseThrow().getStatus()).isEqualTo(EscrowStatus.PARTIALLY_REFUNDED);
        verify(stripe).retrieveEscrowRefund(refundId);
        verify(stripe).retrieveRefundableCharge(paymentIntent);
        verify(stripe).findEscrowReversal("tr_same", attemptId.toString());
        verifyNoMoreInteractions(stripe);
    }

    @Test
    void 元操作者の権限喪失後でもStripeで成功済みの返金だけを重複なく記帳する() {
        String paymentIntent = escrows.findById(escrowId).orElseThrow().getStripePaymentIntentId();
        String destination = accounts.findById(accountId).orElseThrow().getStripeAccountId();
        var attempt = transactions.execute(tx -> {
            var saved = attempts.saveAndFlush(EscrowRefundAttempt.builder().approvalId(UUID.randomUUID())
                    .escrowId(escrowId).actorUserId(adminId).bindingHash("a".repeat(64)).identityHash("b".repeat(64))
                    .operation("REFUND").currency("JPY").stripeRefundAmount(100L).settlementAmount(100L).residualBefore(975L)
                    .stripeRefundedBefore(0L).refundSequence(1).dispatchStartedAt(Instant.now())
                    .stripePaymentIntentId(paymentIntent).stripeChargeId("ch_same").stripeTransferId("tr_same")
                    .stripeTransferReversalId("trr_same").payerDispatchStage(EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED)
                    .feeBearer(FeeBearer.PAYER).status(EscrowRefundAttempt.Status.RESERVED).build());
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", adminId);
            jdbc.update("INSERT INTO escrow_refund_reauthorizations (id, escrow_refund_attempt_id, approval_id, "
                            + "actor_user_id, binding_hash, created_at) VALUES (?, ?, ?, ?, ?, NOW())",
                    uuidBytes(UUID.randomUUID()), uuidBytes(saved.getId()), uuidBytes(UUID.randomUUID()), adminId, "c".repeat(64));
            return saved;
        });
        var metadata = EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt);
        when(stripe.findEscrowRefund(paymentIntent, attempt.getId().toString())).thenReturn(Optional.of(
                new StripePaymentProvider.EscrowRefundDetails("re_unrecorded", "succeeded", paymentIntent, "ch_same",
                        100L, "jpy", null, metadata)));
        when(stripe.retrieveRefundableCharge(paymentIntent)).thenReturn(new StripePaymentProvider.RefundableCharge(
                paymentIntent, "ch_same", 1025L, 100L, "jpy", "tr_same"));
        when(stripe.retrieveTransferDestination("tr_same")).thenReturn(destination);
        when(stripe.retrieveEscrowReversal("tr_same", "trr_same")).thenReturn(
                new StripePaymentProvider.EscrowReversalDetails("trr_same", "tr_same", 100L, "jpy", metadata));

        assertThat(privacy.hasUnresolvedRefunds(adminId)).isTrue();
        reconciliation.reconcileForWithdrawal(adminId);
        reconciliation.reconcileForWithdrawal(adminId);
        assertThat(privacy.clearForWithdrawal(adminId)).isTrue();

        assertThat(refunds.findByEscrowRefundAttemptId(attempt.getId())).get()
                .extracting(RefundEntity::getStripeRefundId, RefundEntity::getStatus, RefundEntity::getAmount)
                .containsExactly("re_unrecorded", RefundStatus.SUCCEEDED, 100L);
        assertThat(attempts.findById(attempt.getId()).orElseThrow().getStatus()).isEqualTo(EscrowRefundAttempt.Status.COMPLETED);
        assertThat(ledger.findByEscrowTransactionIdOrderByCreatedAtAsc(escrowId)).hasSize(2)
                .allSatisfy(entry -> {
                    assertThat(entry.getStripeObjectId()).isEqualTo("re_unrecorded");
                    assertThat(entry.getAmount()).isEqualTo(100L);
                });
        verify(stripe).findEscrowRefund(paymentIntent, attempt.getId().toString());
        verify(stripe).retrieveRefundableCharge(paymentIntent);
        verify(stripe).retrieveTransferDestination("tr_same");
        verify(stripe).retrieveEscrowReversal("tr_same", "trr_same");
        verifyNoMoreInteractions(stripe);
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void 正規入口は送金巻戻しの応答喪失後に元操作者の新しい承認で同じ返金だけを送る() throws Exception {
        try (var valkey = new GenericContainer<>("valkey/valkey:8-alpine").withExposedPorts(6379)) {
            valkey.start();
            var connection = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
            connection.afterPropertiesSet();
            connection.start();
            try {
                var redis = new StringRedisTemplate(connection);
                redis.afterPropertiesSet();
                when(redisTemplate.opsForValue()).thenReturn(redis.opsForValue());
                doAnswer(invocation -> {
                    Object[] raw = invocation.getRawArguments();
                    return redis.execute((RedisScript) raw[0], (List<String>) raw[1], (Object[]) raw[2]);
                }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
                verifyContinuationAtRefundEndpoint();
            } finally {
                connection.destroy();
            }
        }
    }

    private void verifyContinuationAtRefundEndpoint() throws Exception {
        String paymentIntent = escrows.findById(escrowId).orElseThrow().getStripePaymentIntentId();
        String destination = accounts.findById(accountId).orElseThrow().getStripeAccountId();
        var requestBody = json.createObjectNode().put("amount", 100).put("feeBearer", "PAYER");
        String oldToken = tokens.issueAccessToken(adminId, List.of("USER"));
        String newToken = tokens.issueAccessToken(adminId, List.of("USER"));
        var originalActor = new PaymentApprovalActor(adminId, SessionHashUtil.hash(tokens.parseAccessToken(oldToken).getId()));
        var newActor = new PaymentApprovalActor(adminId, SessionHashUtil.hash(tokens.parseAccessToken(newToken).getId()));
        assertThat(newActor.sessionHash()).isNotEqualTo(originalActor.sessionHash());
        when(stripe.resolveTransferIdFromPaymentIntent(paymentIntent)).thenReturn("tr_same");
        when(stripe.retrieveTransferDestination("tr_same")).thenReturn(destination);
        when(stripe.retrieveRefundableCharge(paymentIntent)).thenReturn(new StripePaymentProvider.RefundableCharge(
                paymentIntent, "ch_same", 1025L, 0L, "jpy", "tr_same"));
        doThrow(new BusinessException(PaymentApprovalErrorCode.REQUIRED)).when(stripe).reverseTransfer(
                eq("tr_same"), eq(100L), eq("reversal-" + escrowId + "-1"), any());
        String preparePath = "/api/v1/payment/escrow/{id}/refund/approvals/prepare";
        String writePath = "/api/v1/payment/escrow/{id}/refund";
        String recoveryPath = "/api/v1/payment/escrow/{id}/refund/approvals/recovery";
        var prepared = mvc.perform(post(preparePath, escrowId).header("Authorization", "Bearer " + oldToken)
                        .contentType(MediaType.APPLICATION_JSON).content(requestBody.toString()))
                .andExpect(status().isOk()).andReturn();
        UUID initialId = UUID.fromString(json.readTree(prepared.getResponse().getContentAsString())
                .path("data").path("transactionId").asText());
        var request = new EscrowRefundApprovalService.Request(100L, FeeBearer.PAYER, null, null);
        assertThat(approvals.verify(initialId.toString(), approvalFlow.currentBinding(escrowId, initialId, request, originalActor)))
                .isTrue();
        mvc.perform(post(writePath, escrowId).header("Authorization", "Bearer " + oldToken).contentType(MediaType.APPLICATION_JSON)
                        .content(requestBody.deepCopy().put("transactionId", initialId.toString()).toString()))
                .andExpect(status().isConflict());

        var attempt = transactions.execute(tx -> attempts.findByApprovalId(initialId).orElseThrow());
        assertThat(attempt.getPayerDispatchStage()).isEqualTo(EscrowRefundAttempt.PayerDispatchStage.REVERSAL_DISPATCHED);
        verify(stripe, never()).createConnectRefund(anyString(), anyLong(), anyString(), anyBoolean(), anyBoolean(), anyString(), any());
        var metadata = EscrowRefundRecoveryService.stripeEvidenceMetadata(attempt);
        var reversal = new StripePaymentProvider.EscrowReversalDetails("trr_same", "tr_same", 100L, "jpy", metadata);
        when(stripe.findEscrowReversal("tr_same", attempt.getId().toString())).thenReturn(Optional.of(reversal));
        when(stripe.retrieveEscrowReversal("tr_same", "trr_same")).thenReturn(reversal);
        var continuation = mvc.perform(post(recoveryPath + "/prepare", escrowId).header("Authorization", "Bearer " + newToken))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.operation").value("REFUND_CONTINUE"))
                .andExpect(jsonPath("$.data.stripeRefundAmount").value(100L)).andReturn();
        UUID continuationId = UUID.fromString(json.readTree(continuation.getResponse().getContentAsString())
                .path("data").path("transactionId").asText());
        var binding = recovery.currentBinding(escrowId, continuationId, newActor);
        String continuationBody = json.createObjectNode().put("transactionId", continuationId.toString()).toString();
        mvc.perform(post(recoveryPath + "/complete", escrowId).header("Authorization", "Bearer " + newToken)
                        .contentType(MediaType.APPLICATION_JSON).content(continuationBody))
                .andExpect(status().isConflict());
        verify(stripe, never()).createConnectRefund(anyString(), anyLong(), anyString(), anyBoolean(), anyBoolean(), anyString(), any());
        assertThat(approvals.verify(continuationId.toString(), binding)).isTrue();
        when(stripe.createConnectRefund(paymentIntent, 100L, "requested_by_customer", false, false,
                "refund-" + escrowId + "-1", metadata)).thenReturn(new StripePaymentProvider.ConnectRefundInfo("re_same", "pending"));
        for (int i = 0; i < 2; i++) {
            mvc.perform(post(recoveryPath + "/complete", escrowId).header("Authorization", "Bearer " + newToken)
                            .contentType(MediaType.APPLICATION_JSON).content(continuationBody))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.refundedAmount").value(100L));
        }
        assertThat(attempts.findById(attempt.getId()).orElseThrow().getPayerDispatchStage())
                .isEqualTo(EscrowRefundAttempt.PayerDispatchStage.REFUND_DISPATCHED);
        verify(stripe).reverseTransfer("tr_same", 100L, "reversal-" + escrowId + "-1", metadata);
        verify(stripe).createConnectRefund(paymentIntent, 100L, "requested_by_customer", false, false,
                "refund-" + escrowId + "-1", metadata);
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAYER", "PAYEE"})
    void 元の試行情報が不足する旧返金は再ログインでも復旧せずStripe書込みしない(String feeBearer) throws Exception {
        UUID attempt = transactions.execute(tx -> attempts.saveAndFlush(EscrowRefundAttempt.builder()
                .approvalId(UUID.randomUUID()).escrowId(escrowId).actorUserId(adminId).sessionHash("old-session")
                .bindingHash("a".repeat(64)).identityHash("b".repeat(64)).operation("REFUND")
                .currency("JPY").stripeRefundAmount(100L).requestedAmount(100L)
                .feeBearer(FeeBearer.valueOf(feeBearer)).status(EscrowRefundAttempt.Status.RESERVED).build()).getId());
        String token = tokens.issueAccessToken(adminId, List.of("USER"));
        mvc.perform(post("/api/v1/payment/escrow/{id}/refund/approvals/recovery/prepare", escrowId)
                        .header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"attemptId\":\"" + attempt + "\"}"))
                .andExpect(status().isConflict());
        verifyNoInteractions(stripe);
    }
}
