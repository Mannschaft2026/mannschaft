package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.billing.ContractStatus;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;

/** 継続課金を再開する解約撤回は、署名済み本人の取引承認が必要。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingCancelResumePaymentApprovalIT extends AbstractBillingCancelResumeApiIT {
    private static final String SUB_REF = "sub_cancel_approval_test";
    @Autowired AuthTokenService tokens;
    private Long userId;
    private UUID contractId;
    private String token;

    @BeforeEach
    void setUp() {
        userId = insertUser("resume-approval");
        LocalDateTime end = LocalDateTime.now(clock).plusDays(20).withNano(0);
        contractId = insertContract(userId, ContractStatus.ACTIVE, PRICE_JPY, SUB_REF,
                end, LocalDateTime.now(clock).minusDays(1));
        stubStripeSubscription(SUB_REF, true, end);
        token = tokens.issueAccessToken(userId, List.of("USER"));
    }

    @AfterEach
    void tearDown() { cleanupScope(userId); }

    @Test
    void 承認なしの解約撤回では契約とStripeを変更しない() throws Exception {
        mockMvc.perform(delete(String.format(CANCEL_PATH, contractId))
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0}"))
                .andExpect(status().is4xxClientError())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        assertThat(reloadContract(contractId).getCancelledAt()).isNotNull();
        assertThat(stripeCalls("revertCancelAtPeriodEnd")).isZero();
    }

    @Test
    void 未確認の取引IDでは解約撤回を許可しない() throws Exception {
        mockMvc.perform(delete(String.format(CANCEL_PATH, contractId))
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", newKey())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"version\":0,\"transactionId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().is4xxClientError())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        assertThat(reloadContract(contractId).getCancelledAt()).isNotNull();
        assertThat(stripeCalls("revertCancelAtPeriodEnd")).isZero();
    }
}
