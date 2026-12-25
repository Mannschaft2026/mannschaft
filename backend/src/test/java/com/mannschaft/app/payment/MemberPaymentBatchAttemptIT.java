package com.mannschaft.app.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.service.MemberPaymentApprovalService;
import com.mannschaft.app.payment.service.MemberPaymentBatchApprovalService;
import com.mannschaft.app.payment.service.MemberPaymentBatchAttemptService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 明細一式の永続化と、部分再送時の本人・トークン照合。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MemberPaymentBatchAttemptIT extends AbstractMySqlIntegrationTest {
    @Autowired MemberPaymentBatchAttemptService attempts;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @PersistenceContext EntityManager em;
    private final PaymentApprovalActor actor = new PaymentApprovalActor(100005L, "batch-session");
    private final PaymentApprovalStore.Binding binding = new PaymentApprovalStore.Binding("100005", "batch-session",
            "MEMBERSHIP_BATCH_CHECKOUT", "MULTI_SCOPE", "CART", 2050L, "JPY", "items", "STRIPE_ELEMENT_ONE_TIME");
    private final ApprovedChargeSnapshot snapshot = new ApprovedChargeSnapshot(1025L, "JPY", UUID.randomUUID(),
            "acct_test", null, false, 50L, FeePolicy.defaultPolicy(), 0L);

    private MemberPaymentApprovalService.BatchLine line(long beneficiary, long item) {
        var p = new MemberPaymentApprovalService.Prepared(null, item, "会費", beneficiary, "受益者", "受領者",
                1000L, 25L, 1025L, "JPY");
        return new MemberPaymentApprovalService.BatchLine(p, binding, snapshot, false);
    }
    private MemberPaymentBatchApprovalService.Cart cart(List<MemberPaymentApprovalService.BatchLine> lines) {
        return new MemberPaymentBatchApprovalService.Cart(binding, lines,
                new MemberPaymentBatchApprovalService.Prepared(null, lines.stream().map(MemberPaymentApprovalService.BatchLine::prepared).toList(),
                        2050L, "JPY"));
    }
    @BeforeEach void seedActiveUsers() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            MembershipTestHelper.insertActiveUser(em, 100005L);
            MembershipTestHelper.insertActiveUser(em, 100006L);
            MembershipTestHelper.insertActiveUser(em, 100007L);
        });
    }

    @AfterEach void clean() {
        jdbc.update("DELETE FROM member_payment_batch_approval_lines WHERE approval_id IN "
                + "(SELECT approval_id FROM member_payment_batch_approval_attempts WHERE payer_user_id = ?)", actor.userId());
        jdbc.update("DELETE FROM member_payment_batch_approval_attempts WHERE payer_user_id = ?", actor.userId());
        jdbc.update("DELETE FROM users WHERE id IN (?, ?, ?)", 100005L, 100006L, 100007L);
    }

    @Test void 一式を確定し同一本人とセッションだけが安定した明細IDを再取得する() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, actor, cart(List.of(line(100006, 100008), line(100007, 100009))));
        var first = attempts.findOwned(id, actor);
        var second = attempts.findOwned(id, actor);
        assertThat(first.lines()).hasSize(2);
        assertThat(second.lines()).extracting(MemberPaymentBatchAttemptService.Line::lineId)
                .containsExactlyElementsOf(first.lines().stream().map(MemberPaymentBatchAttemptService.Line::lineId).toList());
        assertThatThrownBy(() -> attempts.findOwned(id, new PaymentApprovalActor(actor.userId(), "different-session")))
                .isInstanceOf(BusinessException.class);
    }
    @Test void 一部成功した明細は同一結果に収束し別の結果や別セッションを拒否する() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, actor, cart(List.of(line(100006, 100008), line(100007, 100009))));
        var lines = attempts.findOwned(id, actor).lines();
        UUID first = lines.get(0).lineId();
        attempts.recordPayment(id, first, 123456L, actor);
        attempts.recordPayment(id, first, 123456L, actor);
        assertThatThrownBy(() -> attempts.recordPayment(id, first, 123457L, actor)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> attempts.recordPayment(id, lines.get(1).lineId(), 123458L,
                new PaymentApprovalActor(actor.userId(), "different-session"))).isInstanceOf(BusinessException.class);
        var saved = attempts.findOwned(id, actor).lines();
        assertThat(saved.get(0).memberPaymentId()).isEqualTo(123456L);
        assertThat(saved.get(1).memberPaymentId()).isNull();
    }

    @Test void 明細が重複すれば親も含めて全体をロールバックする() {
        UUID id = UUID.randomUUID();
        var line = line(100006, 100008);
        assertThatThrownBy(() -> attempts.reserve(id, actor, cart(List.of(line, line))))
                .isInstanceOf(BusinessException.class);
        assertThat(attempts.findOwned(id, actor)).isNull();
    }
}
