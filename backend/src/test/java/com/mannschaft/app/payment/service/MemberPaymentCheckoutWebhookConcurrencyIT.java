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
import java.math.BigDecimal;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;

/** Checkout 完了と期限切れが並行しても、後から CANCELLED が PAID を上書きしない。 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MemberPaymentCheckoutWebhookConcurrencyIT extends AbstractMySqlIntegrationTest {
    @Autowired MemberPaymentWebhookService webhook;
    @Autowired MemberPaymentRepository payments;
    @Autowired PaymentItemRepository items;
    private Long itemId;
    private Long paymentId;

    @AfterEach void clean() {
        if (paymentId != null) payments.deleteById(paymentId);
        if (itemId != null) items.deleteById(itemId);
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
