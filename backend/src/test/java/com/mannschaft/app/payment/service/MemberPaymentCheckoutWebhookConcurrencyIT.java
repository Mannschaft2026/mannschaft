package com.mannschaft.app.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.tournament.fee.TournamentTeamFeeAccessService;
import com.mannschaft.app.tournament.fee.TournamentFeeTargetScope;
import com.mannschaft.app.tournament.fee.TournamentTeamFeeAttemptService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Checkout 完了と期限切れが並行しても、後から CANCELLED が PAID を上書きしない。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MemberPaymentCheckoutWebhookConcurrencyIT extends AbstractMySqlIntegrationTest {
    @Autowired MemberPaymentWebhookService webhook;
    @Autowired MemberPaymentRepository payments;
    @Autowired PaymentItemRepository items;
    @Autowired TournamentTeamFeeAttemptService teamAttempts;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @PersistenceContext EntityManager entityManager;
    private Long itemId;
    private Long paymentId;
    private UUID teamApprovalId;

    @BeforeEach void seedPayer() {
        new TransactionTemplate(transactionManager).executeWithoutResult(
                tx -> MembershipTestHelper.insertActiveUser(entityManager, 100022L));
    }

    @AfterEach void clean() {
        if (teamApprovalId != null) jdbc.update("DELETE FROM tournament_team_fee_approval_attempts WHERE approval_id = ?", teamApprovalId.toString());
        if (paymentId != null) payments.deleteById(paymentId);
        if (itemId != null) items.deleteById(itemId);
        jdbc.update("DELETE FROM users WHERE id = ?", 100022L);
    }

    @Test void チームcheckoutのsession保存と早着webhookはPAIDを保持する() throws Exception {
        var item = items.saveAndFlush(PaymentItemEntity.builder().organizationId(100021L).name("並行大会チーム費")
                .type(PaymentItemType.ITEM).amount(BigDecimal.valueOf(1000)).currency("JPY").build());
        itemId = item.getId();
        UUID fee = UUID.randomUUID();
        teamApprovalId = UUID.randomUUID();
        var actor = new PaymentApprovalActor(100022L, "team-webhook-session");
        var context = new TournamentTeamFeeAccessService.TeamApprovalContext(100021L, 100023L, "大会", fee, 100024L,
                "team-test", itemId, "参加費", null, TournamentFeeTargetScope.ALL_TEAMS, null,
                BigDecimal.valueOf(1000), "JPY", "price_test");
        var binding = new PaymentApprovalStore.Binding(actor.userId().toString(), actor.sessionHash(),
                "TOURNAMENT_TEAM_FEE_CHECKOUT", "TEAM:100024", fee.toString(), 1000, "JPY", "contents", "STRIPE_CHECKOUT");
        teamAttempts.reserve(teamApprovalId, context, actor, "key", binding);
        teamAttempts.start(teamApprovalId, locked -> "cus_team");
        paymentId = teamAttempts.find(teamApprovalId).paymentId();
        var details = new StripePaymentProvider.WebhookPaymentDetails("cus_team", "JPY", 1000L, "paid", "payment",
                "team-fee-" + teamApprovalId);
        var event = new StripePaymentProvider.WebhookEventInfo("checkout.session.completed", "cs_team", "pi_team",
                paymentId.toString(), null, null, null, null, null, null, null, details);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var one = executor.submit(() -> { start.await(); teamAttempts.recordSession(teamApprovalId, "cs_team"); return null; });
            var two = executor.submit(() -> { start.await(); webhook.handleCheckoutCompleted(event); return null; });
            start.countDown();
            one.get(30, TimeUnit.SECONDS);
            two.get(30, TimeUnit.SECONDS);
        }
        var saved = payments.findById(paymentId).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(saved.getStripeCheckoutSessionId()).isEqualTo("cs_team");
    }

    @Test void checkout完了と期限切れの並行配送は支払い済みに収束する() throws Exception {
        var item = items.saveAndFlush(PaymentItemEntity.builder().organizationId(100021L).name("並行大会費")
                .type(PaymentItemType.ITEM).amount(BigDecimal.valueOf(1000)).currency("JPY").build());
        itemId = item.getId();
        var payment = payments.saveAndFlush(MemberPaymentEntity.builder().userId(100022L).paymentItemId(itemId)
                .amountPaid(BigDecimal.valueOf(1000)).currency("JPY").paymentMethod(PaymentMethod.STRIPE)
                .status(PaymentStatus.PENDING).build());
        paymentId = payment.getId();
        var completed = new StripePaymentProvider.WebhookEventInfo("checkout.session.completed", "cs_test",
                "pi_test", paymentId.toString(), null, BigDecimal.valueOf(1000), null, null, null, null, null);
        var expired = new StripePaymentProvider.WebhookEventInfo("checkout.session.expired", "cs_test",
                null, paymentId.toString(), null, null, null, null, null, null, null);
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var one = executor.submit(() -> { start.await(); webhook.handleCheckoutCompleted(completed); return null; });
            var two = executor.submit(() -> { start.await(); webhook.handleCheckoutExpired(expired); return null; });
            start.countDown();
            one.get(30, TimeUnit.SECONDS);
            two.get(30, TimeUnit.SECONDS);
        }
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PAID);
    }
}
