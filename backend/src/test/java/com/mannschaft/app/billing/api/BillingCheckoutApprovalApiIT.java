package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.EntitlementScopeKind;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 署名済み JWT・実 Security/MySQL で、確定見積りの直接実行を拒む契約。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingCheckoutApprovalApiIT extends AbstractBillingPlanChangeApiIT {
    @Autowired AuthTokenService tokens;
    @Autowired BillingQuoteRepository quotes;
    @Autowired @Qualifier("wallClock") Clock wallClock;
    @MockitoBean BillingStripeCheckoutGateway checkoutGateway;
    private UUID quoteId;
    private String token;

    @BeforeEach
    void setup() {
        userId = insertUser("checkout-approval");
        customerId = insertCustomer(userId);
        toBandId = insertBand(TO_PLAN_KEY, TO_AMOUNT, BillingPriceVersionStatus.ACTIVE,
                TO_STRIPE_PRICE_REF, 1, null);
        Instant now = wallClock.instant();
        ZoneId zone = ZoneId.of("Asia/Tokyo");
        LocalDate today = LocalDate.ofInstant(now, zone);
        LocalDate first = today.withDayOfMonth(1);
        int remaining = today.lengthOfMonth() - today.getDayOfMonth() + 1;
        long includingTax = (3300L * remaining + today.lengthOfMonth() / 2L) / today.lengthOfMonth();
        long excludingTax = (3000L * remaining + today.lengthOfMonth() / 2L) / today.lengthOfMonth();
        var initial = new BillingMoney("JPY", includingTax, excludingTax, includingTax - excludingTax, "消費税", 1000);
        var monthly = new BillingMoney("JPY", 3300L, 3000L, 300L, "消費税", 1000);
        var snapshot = new BillingQuoteSnapshot(null, userId, EntitlementScopeKind.USER, userId,
                customerId, BillingProductKind.PLAN, TO_PLAN_KEY, toBandId, TO_STRIPE_PRICE_REF, null,
                initial, monthly, "{\"name\":\"消費税\",\"rateBasisPoints\":1000}",
                first.atStartOfDay(zone).toInstant(), first.plusMonths(1).atStartOfDay(zone).toInstant(),
                now.minusSeconds(1), null, "a".repeat(64), now.plusSeconds(600), null, 0L);
        quoteId = quotes.save(snapshot).quoteId();
        token = tokens.issueAccessToken(userId, List.of("USER"));
        when(checkoutGateway.createSubscription(any())).thenReturn(new BillingStripeCheckoutResult(
                "cs_approval_test", "https://checkout.stripe.com/c/pay/cs_approval_test", now.plusSeconds(600)));
    }

    @AfterEach
    void teardown() {
        transactionTemplate.executeWithoutResult(tx -> {
            entityManager.createNativeQuery("DELETE FROM billing_quotes WHERE actor_id = :id")
                    .setParameter("id", userId).executeUpdate();
            entityManager.createNativeQuery("DELETE FROM active_contract_pointers WHERE scope_id = :id")
                    .setParameter("id", userId).executeUpdate();
        });
        cleanupScope();
    }

    @Test
    void 未承認の見積り実行は契約予約とStripe起票の前に拒否する() throws Exception {
        mockMvc.perform(post("/api/v1/me/billing/checkout-sessions")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quoteId\":\"" + quoteId + "\"}"))
                .andExpect(status().is4xxClientError())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        assertThat(quotes.findById(quoteId)).get().extracting(BillingQuoteSnapshot::consumedAt).isNull();
        assertThat(billingContractRepository.findAll().stream()
                .filter(contract -> userId.equals(contract.getScopeId())).toList()).isEmpty();
        verifyNoInteractions(checkoutGateway);
    }
}
