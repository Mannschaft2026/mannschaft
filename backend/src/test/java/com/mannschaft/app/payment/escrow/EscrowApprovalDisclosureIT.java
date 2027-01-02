package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.payment.connect.ScopeKind;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;
import java.util.List;

import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.is;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** AC-12: 承認前の双方の照会で決済を実行できる情報を返さない。 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class EscrowApprovalDisclosureIT extends AbstractMySqlIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService tokens;
    @Autowired private EscrowTransactionRepository escrows;
    @MockitoBean private StripePaymentProvider stripe;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 未承認の本人は両照会でclientSecretを取得できない(boolean recruitmentPath) throws Exception {
        EscrowTransactionEntity escrow = escrows.saveAndFlush(EscrowTransactionEntity.builder()
                .sourceKind(EscrowSourceKind.RECRUITMENT).sourceId(812345L).sourceParticipantId(812346L)
                .captureMode(EscrowCaptureMode.MANUAL).payerScopeKind(ScopeKind.USER).payerScopeId(999L)
                .payerStripeCustomerId("cus_test").payeeKind(ScopeKind.TEAM)
                .payeeConnectAccountId(UUID.fromString("019607a0-0000-7000-8000-0000000000aa"))
                .organizationId(55L).faceAmount(1000L).amount(1025L).currency("JPY")
                .applicationFeeAmount(50L).feePolicyKey("DEFAULT")
                .status(EscrowStatus.PENDING_CONFIRMATION).stripePaymentIntentId("pi_test")
                .stripeIdempotencyKey("approval-disclosure-" + UUID.randomUUID()).build());
        when(stripe.retrievePaymentIntentClientSecret("pi_test"))
                .thenReturn(new StripePaymentProvider.PaymentIntentInfo("pi_test", "secret_test", "requires_confirmation"));
        String bearer = "Bearer " + tokens.issueAccessToken(999L, List.of("USER"));
        String path = recruitmentPath ? "/api/v1/payment/escrow/recruitment/812345/812346/payment-intent"
                : "/api/v1/payment/escrow/" + escrow.getId();
        mvc.perform(get(path).header("Authorization", bearer))
                .andExpect(status().is(anyOf(is(200), is(409))))
                .andExpect(jsonPath("$.data.clientSecret").doesNotExist());
        verifyNoInteractions(stripe);
    }
}
