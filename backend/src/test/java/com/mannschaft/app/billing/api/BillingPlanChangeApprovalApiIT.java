package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.http.MediaType;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 見積りを持つ正規ユーザーでも、取引の本人確認前には変更を予約しない。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPlanChangeApprovalApiIT extends AbstractBillingPlanChangeApiIT {
    @Autowired private AuthTokenService tokens;
    @BeforeEach void setup() { seedUpgradableContract("approval"); }
    @AfterEach void teardown() { cleanupScope(); }

    @Test
    void 本人確認なしの直接変更は拒否し変更行とStripe起票を作らない() throws Exception {
        UUID previewId = createPreviewId();
        clearInvocations(planChangeGateway);
        String token = tokens.issueAccessToken(userId, List.of("USER"));
        mockMvc.perform(post(String.format(CHANGES_PATH, contractId))
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", newKey()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"previewId\":\"" + previewId + "\",\"version\":" + contractVersion() + "}"))
                .andExpect(status().is4xxClientError());
        assertThat(changesOf()).isEmpty();
        assertThat(planChangeCalls("applyPlanChange")).isZero();
    }
}
