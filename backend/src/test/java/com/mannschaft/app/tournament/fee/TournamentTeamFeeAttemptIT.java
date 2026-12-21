package com.mannschaft.app.tournament.fee;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 別代表を含む同一チーム費の競合と、元払い手の再送境界。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class TournamentTeamFeeAttemptIT extends AbstractMySqlIntegrationTest {
    @Autowired TournamentTeamFeeAttemptService attempts;
    @Autowired TournamentTeamFeeWebhookVerifier verifier;
    @Autowired MemberPaymentRepository payments;
    @Autowired PaymentItemRepository items;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @PersistenceContext EntityManager em;
    private final PaymentApprovalActor actor = new PaymentApprovalActor(100011L, "team-session");
    private final UUID feeId = UUID.randomUUID();
    private Long itemId;
    private TournamentTeamFeeAccessService.TeamApprovalContext context;
    private PaymentApprovalStore.Binding binding;

    @BeforeEach void setup() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            MembershipTestHelper.insertActiveUser(em, 100011L);
            MembershipTestHelper.insertActiveUser(em, 100015L);
        });
        var item = items.saveAndFlush(PaymentItemEntity.builder().organizationId(100012L).name("大会費")
                .type(PaymentItemType.ITEM).amount(BigDecimal.valueOf(1000)).currency("JPY").build());
        itemId = item.getId();
        context = new TournamentTeamFeeAccessService.TeamApprovalContext(100012L, 100013L, "大会", feeId, 100014L, "team-test",
                itemId, "参加費", null, TournamentFeeTargetScope.ALL_TEAMS, null, BigDecimal.valueOf(1000), "JPY", "price_test");
        binding = new PaymentApprovalStore.Binding("100011", "team-session", "TOURNAMENT_TEAM_FEE_CHECKOUT",
                "TEAM:100014", feeId.toString(), 1000L, "JPY", "approved-context", "STRIPE_CHECKOUT");
    }
    private PaymentApprovalStore.Binding otherBinding() {
        return new PaymentApprovalStore.Binding("100015", "other-session", "TOURNAMENT_TEAM_FEE_CHECKOUT",
                "TEAM:100014", feeId.toString(), 1000L, "JPY", "approved-context", "STRIPE_CHECKOUT");
    }
    @AfterEach void clean() {
        var ids = jdbc.queryForList("SELECT member_payment_id FROM tournament_team_fee_approval_attempts WHERE payment_item_id = ?",
                Long.class, itemId).stream().filter(java.util.Objects::nonNull).toList();
        jdbc.update("DELETE FROM tournament_team_fee_approval_attempts WHERE payment_item_id = ?", itemId);
        payments.deleteAllById(ids);
        if (itemId != null) items.deleteById(itemId);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", 100011L, 100015L);
    }
    @Test void 別代表には元試行を返さず同じチーム費を並行予約させない() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, context, actor, "key", binding);
        var attempt = attempts.find(id);
        attempts.requireSame(attempt, actor, "key", binding);
        assertThatThrownBy(() -> attempts.requireSame(attempt, new PaymentApprovalActor(100015L, "other-session"),
                "key", binding)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> attempts.reserve(UUID.randomUUID(), context,
                new PaymentApprovalActor(100015L, "other-session"), "other-key", otherBinding())).isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM tournament_team_fee_approval_attempts WHERE payment_item_id = ?",
                Integer.class, itemId)).isEqualTo(1);
    }
    @Test void 送信前に限って予約を放棄し新しい代表の支払いを許可する() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, context, actor, "key", binding);
        Long paymentId = attempts.find(id).paymentId();
        attempts.abandonReserved(id, actor, "key");
        assertThat(payments.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        attempts.reserve(UUID.randomUUID(), context, new PaymentApprovalActor(100015L, "other-session"), "other", otherBinding());
    }
    @Test void webhookは保存された会計額顧客セッションと参照を全て照合する() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, context, actor, "key", binding);
        attempts.start(id, locked -> "cus_test");
        attempts.recordSession(id, "cs_test");
        Long paymentId = attempts.find(id).paymentId();
        String ref = "team-fee-" + id;
        assertThat(verifier.matches(paymentId, BigDecimal.valueOf(1000), "cs_test", "cus_test", "JPY", 1000L, ref)).isTrue();
        assertThat(verifier.matches(paymentId, BigDecimal.valueOf(1000), "cs_other", "cus_test", "JPY", 1000L, ref)).isFalse();
        assertThat(verifier.matches(paymentId, BigDecimal.valueOf(1000), "cs_test", "cus_other", "JPY", 1000L, ref)).isFalse();
        assertThat(verifier.matches(paymentId, BigDecimal.valueOf(1000), "cs_test", "cus_test", "USD", 1000L, ref)).isFalse();
        assertThat(verifier.matches(paymentId, BigDecimal.valueOf(1000), "cs_test", "cus_test", "JPY", 999L, ref)).isFalse();
    }

    @Test void 期限切れが確定した元セッションだけを閉じて新規支払いを許す() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, context, actor, "key", binding);
        attempts.start(id, locked -> "cus_test");
        attempts.recordSession(id, "cs_expired_test");
        assertThatThrownBy(() -> attempts.expireSession(id, "cs_other")).isInstanceOf(BusinessException.class);
        attempts.expireSession(id, "cs_expired_test");
        assertThat(attempts.find(id).state()).isEqualTo("EXPIRED");
        assertThat(payments.findById(attempts.find(id).paymentId()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        attempts.reserve(UUID.randomUUID(), context, new PaymentApprovalActor(100015L, "other-session"), "other", otherBinding());
    }

    @Test void 送信開始後の不確定な試行は放棄できない() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, context, actor, "key", binding);
        attempts.start(id, locked -> "cus_test");
        attempts.abandonReserved(id, actor, "key");
        assertThat(attempts.find(id).state()).isEqualTo("SENDING");
        assertThatThrownBy(() -> attempts.reserve(UUID.randomUUID(), context,
                new PaymentApprovalActor(100015L, "other-session"), "other", otherBinding())).isInstanceOf(BusinessException.class);
    }
}
