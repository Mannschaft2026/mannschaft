package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.AuthTokenService;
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
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.support.TransactionTemplate;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 送信正本のない旧試行は再ログイン後も推測復旧せず、Stripe への新規送信を行わない。 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EscrowRefundRecoveryContractIT extends AbstractMySqlIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TransactionTemplate transactions;
    @Autowired private EscrowTransactionRepository escrows;
    @Autowired private ConnectAccountRepository accounts;
    @Autowired private EscrowRefundAttemptRepository attempts;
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
            jdbc.update("INSERT INTO users (email, last_name, first_name, display_name, status, is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) VALUES (?, 'A', 'B', 'A B', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())", email);
            adminId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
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
