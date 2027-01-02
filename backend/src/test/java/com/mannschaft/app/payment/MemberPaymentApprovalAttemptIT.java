package com.mannschaft.app.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.escrow.ApprovedChargeSnapshot;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.junit.jupiter.api.AfterEach;
import com.mannschaft.app.payment.service.MemberPaymentApprovalAttemptService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 永続試行の競合と本人・トークン・明細の再送照合を実 MySQL で検証する。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MemberPaymentApprovalAttemptIT extends AbstractMySqlIntegrationTest {
    @Autowired MemberPaymentApprovalAttemptService attempts;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactionManager;
    @PersistenceContext EntityManager em;
    @Autowired MemberPaymentRepository payments;
    @Autowired PaymentItemRepository items;
    private Long createdItem;
    private Long createdPayment;
    private final PaymentApprovalActor actor = new PaymentApprovalActor(100001L, "session-one");
    private final PaymentApprovalStore.Binding binding = new PaymentApprovalStore.Binding("100001", "session-one",
            "MEMBERSHIP_CHECKOUT", "TEAM:3", "100003", 1025L, "JPY", "approved-items", "STRIPE_ELEMENT_ONE_TIME");
    private final ApprovedChargeSnapshot snapshot = new ApprovedChargeSnapshot(1025L, "JPY", UUID.randomUUID(),
            "acct_test", null, false, 50L, FeePolicy.defaultPolicy(), 0L);

    @BeforeEach
    void seedActiveUsers() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            MembershipTestHelper.insertActiveUser(em, 100001L);
            MembershipTestHelper.insertActiveUser(em, 100002L);
        });
    }

    @AfterEach
    void cleanPaymentFixture() {
        jdbc.update("DELETE FROM member_payment_approval_attempts WHERE payer_user_id = ?", actor.userId());
        if (createdPayment != null) payments.deleteById(createdPayment);
        if (createdItem != null) items.deleteById(createdItem);
        jdbc.update("DELETE FROM users WHERE id IN (?, ?)", 100001L, 100002L);
    }

    @Test
    void 取消した試行は新しい承認で再払いできる() {
        var item = items.saveAndFlush(PaymentItemEntity.builder().teamId(100004L).name("再払い")
                .type(PaymentItemType.ANNUAL_FEE).amount(BigDecimal.valueOf(1000)).currency("JPY").build());
        createdItem = item.getId();
        UUID first = UUID.randomUUID();
        attempts.reserve(first, createdItem, 100002L, actor, "cancelled-1", binding, snapshot, false);
        var payment = payments.saveAndFlush(MemberPaymentEntity.builder().userId(100002L).paymentItemId(createdItem)
                .amountPaid(BigDecimal.valueOf(1000)).currency("JPY").paymentMethod(PaymentMethod.STRIPE)
                .status(PaymentStatus.CANCELLED).build());
        createdPayment = payment.getId();
        attempts.startSending(first, attempt -> { });
        attempts.recordPayment(first, createdPayment);
        attempts.reserve(UUID.randomUUID(), createdItem, 100002L, actor, "cancelled-2", binding, snapshot, false);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_payment_approval_attempts WHERE payer_user_id = 100001", Integer.class)).isEqualTo(2);
    }

    @Test
    void 有効期限切れの過去の年会費は再び支払える() {
        var item = items.saveAndFlush(PaymentItemEntity.builder().teamId(100004L).name("期限切れ会費")
                .type(PaymentItemType.ANNUAL_FEE).amount(BigDecimal.valueOf(1000)).currency("JPY").build());
        createdItem = item.getId();
        UUID first = UUID.randomUUID();
        attempts.reserve(first, createdItem, 100002L, actor, "expired-1", binding, snapshot, false);
        var payment = payments.saveAndFlush(MemberPaymentEntity.builder().userId(100002L).paymentItemId(createdItem)
                .amountPaid(BigDecimal.valueOf(1000)).currency("JPY").paymentMethod(PaymentMethod.STRIPE)
                .status(PaymentStatus.PAID).validUntil(LocalDate.now().minusYears(5)).build());
        createdPayment = payment.getId();
        attempts.startSending(first, attempt -> { });
        attempts.recordPayment(first, createdPayment);
        attempts.reserve(UUID.randomUUID(), createdItem, 100002L, actor, "expired-2", binding, snapshot, false);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_payment_approval_attempts WHERE payer_user_id = 100001", Integer.class)).isEqualTo(2);
    }

    @Test
    void 未完了決済や有効な支払いがある会費は新しく予約できない() {
        var item = items.saveAndFlush(PaymentItemEntity.builder().teamId(100004L).name("決済中会費")
                .type(PaymentItemType.ANNUAL_FEE).amount(BigDecimal.valueOf(1000)).currency("JPY").build());
        createdItem = item.getId();
        var payment = payments.saveAndFlush(MemberPaymentEntity.builder().userId(100002L).paymentItemId(createdItem)
                .amountPaid(BigDecimal.valueOf(1000)).currency("JPY").paymentMethod(PaymentMethod.STRIPE)
                .status(PaymentStatus.PENDING).build());
        createdPayment = payment.getId();
        assertThatThrownBy(() -> attempts.reserve(UUID.randomUUID(), createdItem, 100002L, actor,
                "pending", binding, snapshot, false)).isInstanceOf(BusinessException.class);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_payment_approval_attempts WHERE payer_user_id = 100001", Integer.class)).isZero();
    }

    @Test
    void 送信前の放棄だけが義務枠を解放し送信開始後は解放しない() {
        UUID reserved = UUID.randomUUID();
        attempts.reserve(reserved, 100003L, 100002L, actor, "reserved-key", binding, snapshot, false);
        attempts.abandonReserved(reserved, actor, "wrong-key");
        assertThat(attempts.find(reserved).state()).isEqualTo("RESERVED");
        attempts.abandonReserved(reserved, actor, "reserved-key");
        assertThat(attempts.find(reserved).state()).isEqualTo("ABANDONED");

        UUID sending = UUID.randomUUID();
        attempts.reserve(sending, 100003L, 100002L, actor, "sending-key", binding, snapshot, false);
        var started = attempts.startSending(sending, attempt -> { });
        assertThat(started.state()).isEqualTo("SENDING");
        assertThat(started.sendingStartedAt()).isNotNull();
        attempts.abandonReserved(sending, actor, "sending-key");
        assertThat(attempts.find(sending).state()).isEqualTo("SENDING");
        assertThatThrownBy(() -> attempts.reserve(UUID.randomUUID(), 100003L, 100002L, actor,
                "other-approval", binding, snapshot, false)).isInstanceOf(BusinessException.class);
    }

    @Test
    void 期限切れの送信前予約は解放し送信済み不明は古くても解放しない() {
        UUID oldReservation = UUID.randomUUID();
        attempts.reserve(oldReservation, 100003L, 100002L, actor, "old-reservation", binding, snapshot, false);
        jdbc.update("UPDATE member_payment_approval_attempts SET created_at = DATE_SUB(NOW(), INTERVAL 6 MINUTE) "
                + "WHERE approval_id = ?", oldReservation.toString());
        UUID sending = UUID.randomUUID();
        attempts.reserve(sending, 100003L, 100002L, actor, "sending", binding, snapshot, false);
        assertThat(attempts.find(oldReservation).state()).isEqualTo("ABANDONED");
        attempts.startSending(sending, attempt -> { });
        jdbc.update("UPDATE member_payment_approval_attempts SET created_at = DATE_SUB(NOW(), INTERVAL 2 DAY) "
                + "WHERE approval_id = ?", sending.toString());
        assertThatThrownBy(() -> attempts.reserve(UUID.randomUUID(), 100003L, 100002L, actor,
                "next", binding, snapshot, false)).isInstanceOf(BusinessException.class);
        assertThat(attempts.find(sending).state()).isEqualTo("SENDING");
    }

    @Test
    void 送信前に放棄した明細は同じ親取引と本人だけ再予約できる() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, 100003L, 100002L, actor, "batch-key", binding, snapshot, false);
        attempts.abandonReserved(id, actor, "batch-key");
        assertThatThrownBy(() -> attempts.reopen(id, 100003L, 100002L,
                new PaymentApprovalActor(actor.userId(), "other-session"), "batch-key", binding, false))
                .isInstanceOf(BusinessException.class);
        attempts.reopen(id, 100003L, 100002L, actor, "batch-key", binding, false);
        assertThat(attempts.find(id).state()).isEqualTo("RESERVED");
        attempts.startSending(id, attempt -> { });
        assertThatThrownBy(() -> attempts.reopen(id, 100003L, 100002L, actor, "batch-key", binding, false))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void 送信前検証で失敗すれば送信状態にしない() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, 100003L, 100002L, actor, "key", binding, snapshot, false);
        assertThatThrownBy(() -> attempts.startSending(id, attempt -> {
            throw new BusinessException(com.mannschaft.app.auth.PaymentApprovalErrorCode.REQUIRED);
        })).isInstanceOf(BusinessException.class);
        assertThat(attempts.find(id).state()).isEqualTo("RESERVED");
        attempts.abandonReserved(id, actor, "key");
        assertThat(attempts.find(id).state()).isEqualTo("ABANDONED");
    }

    @Test
    void 保存した本人とトークンと取引だけを再送できる() {
        UUID id = UUID.randomUUID();
        attempts.reserve(id, 100003L, 100002L, actor, "key-1", binding, snapshot, false);
        var saved = attempts.find(id);
        assertThat(saved).isNotNull();
        assertThat(saved.snapshot()).isEqualTo(snapshot);
        attempts.requireSame(saved, id, 100003L, 100002L, actor, "key-1", binding);
        assertThatThrownBy(() -> attempts.requireSame(saved, id, 100003L, 100002L,
                new PaymentApprovalActor(100001L, "other-session"), "key-1", binding)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> attempts.requireSame(saved, id, 100003L, 100002L, actor, "other-key", binding))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void 別承認の同一会費義務は並行しても一件だけ予約する() throws Exception {
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var tasks = java.util.stream.IntStream.range(0, 2).mapToObj(i -> executor.submit(() -> {
                start.await();
                try {
                    attempts.reserve(UUID.randomUUID(), 100003L, 100002L, actor, "key-" + i, binding, snapshot, false);
                    return true;
                } catch (RuntimeException rejected) {
                    return false;
                }
            })).toList();
            start.countDown();
            int successes = 0;
            for (var task : tasks) if (task.get(30, TimeUnit.SECONDS)) successes++;
            assertThat(successes).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_payment_approval_attempts WHERE payer_user_id = 100001", Integer.class)).isEqualTo(1);
        }
    }

    @Test
    void 寄付は別の承認で再び支払える() {
        attempts.reserve(UUID.randomUUID(), 100003L, 100002L, actor, "donation-1", binding, snapshot, true);
        attempts.reserve(UUID.randomUUID(), 100003L, 100002L, actor, "donation-2", binding, snapshot, true);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_payment_approval_attempts WHERE payer_user_id = 100001", Integer.class)).isEqualTo(2);
    }
}
