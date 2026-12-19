package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.billing.BillingContractChangeStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 本人の JWT でも、本人確認済み試行へ結び付かない clientSecret は返さない。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPaymentActionApprovalApiIT extends AbstractBillingPaymentActionApiIT {
    @Autowired AuthTokenService tokens;
    @BeforeEach void setup() { seedUpgradableContract("action-approval"); }
    @AfterEach void teardown() { cleanupScope(); }
    @Test
    void 承認試行のない変更は決済情報を返さない() throws Exception {
        UUID change = insertChange(insertPlanChangeOperationWithoutPointer(), BillingContractChangeStatus.REQUIRES_ACTION,
                userId, Instant.now(clock).plusSeconds(3600));
        stubPaymentAction(Instant.now(clock).plusSeconds(900));
        clearInvocations(planChangeGateway, billingPaymentGateway);
        mockMvc.perform(get(String.format(PAYMENT_ACTION_PATH, contractId, change))
                        .header("Authorization", "Bearer " + tokens.issueAccessToken(userId, List.of("USER"))))
                .andExpect(status().is4xxClientError())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        assertThat(gatewayInvocations()).isZero();
    }
}
