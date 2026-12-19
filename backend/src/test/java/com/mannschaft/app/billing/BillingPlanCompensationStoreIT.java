package com.mannschaft.app.billing;

import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.UUID;
import static org.assertj.core.api.Assertions.assertThat;

@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class BillingPlanCompensationStoreIT extends AbstractMySqlIntegrationTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Test void 同一証跡と同一試行だけをCASし不明中は返金しない() {
        var store = new BillingPlanCompensationStore(jdbc);
        String id = UUID.randomUUID().toString();
        var reservation = reservation(id);
        assertThat(store.reserve(reservation)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.bindFinalized(reservation, "in_"+id, "pi_"+id)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.recordPaid(id, "evt_"+id, id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY")).isFalse();
        assertThat(store.claimPaymentDispatch(id, "wrong")).isFalse();
        assertThat(store.claimPaymentDispatch(id, reservation.payKey())).isTrue();
        assertThat(store.claimPaymentDispatch(id, reservation.payKey())).isFalse();
        assertThat(store.recordPaid(id, "evt_"+id, id, "cus_"+id, "sub_"+id, "in_wrong", "pi_"+id, "pm_"+id, 777, "JPY")).isFalse();
        assertThat(store.recordPaid(id, "evt_"+id, id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY")).isTrue();
        assertThat(store.recordPaid(id, "evt_"+id, id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY")).isFalse();
        assertThat(store.startSwitch(id, "switch_"+id)).isTrue();
        assertThat(store.startSwitch(id, "switch_other")).isFalse();
        assertThat(store.startRefund(id, "refund_"+id)).isFalse();
        assertThat(store.switchUnknown(id, "switch_"+id)).isTrue();
        assertThat(store.startRefund(id, "refund_"+id)).isFalse();
        assertThat(store.switchImpossible(id, "switch_other")).isFalse();
        assertThat(store.switchImpossible(id, "switch_"+id)).isTrue();
        assertThat(store.startRefund(id, "refund_"+id)).isTrue();
        new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(
                status -> assertThat(store.switchApplied(id, "switch_"+id)).isFalse());
        assertThat(store.startRefund(id, "refund_"+id)).isFalse();
        assertThat(store.refundConfirmed(id, "refund_other", "re_"+id, "pi_"+id, 777, "JPY")).isFalse();
        assertThat(store.refundConfirmed(id, "refund_"+id, "re_"+id, "pi_"+id, 777, "JPY")).isTrue();
        assertThat(store.refundConfirmed(id, "refund_"+id, "re_"+id, "pi_"+id, 777, "JPY")).isFalse();
        assertThat(store.read(id).refundRef()).isEqualTo("re_"+id);
        assertThat(store.read(id).paidEvent()).isEqualTo("evt_"+id);
    }
    @Test void 並行した切替試行は一つだけ予約される() throws Exception {
        var store = new BillingPlanCompensationStore(jdbc);
        String id = UUID.randomUUID().toString();
        var reservation = reservation(id);
        assertThat(store.reserve(reservation)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.bindFinalized(reservation, "in_"+id, "pi_"+id)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.claimPaymentDispatch(id, reservation.payKey())).isTrue();
        assertThat(store.recordPaid(id, "evt_"+id, id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY")).isTrue();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var gate = new java.util.concurrent.CountDownLatch(1);
        try {
            var a = pool.submit(() -> { gate.await(); return store.startSwitch(id, "first_"+id); });
            var b = pool.submit(() -> { gate.await(); return store.startSwitch(id, "second_"+id); });
            gate.countDown();
            assertThat((a.get() ? 1 : 0) + (b.get() ? 1 : 0)).isEqualTo(1);
            assertThat(store.read(id).state()).isEqualTo("SWITCH_CALLING");
        } finally { pool.shutdownNow(); }
    }
    @Test void 予約再送と条件変更を分け確定請求を一度だけ結ぶ() {
        var store = new BillingPlanCompensationStore(jdbc);
        String id = UUID.randomUUID().toString();
        var r = reservation(id);
        assertThat(store.reserve(r)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.reserve(r)).isEqualTo(BillingPlanCompensationStore.ReservationResult.REPLAY);
        assertThat(store.readReservation(id)).isEqualTo(r);
        assertThat(r.createKey()).isEqualTo("plan-invoice:"+id+":create");
        assertThat(r.finalizeKey()).isEqualTo("plan-invoice:"+id+":finalize");
        assertThat(r.payKey()).isEqualTo("plan-invoice:"+id+":pay");
        assertThat(store.existsForOperation(UUID.fromString(id))).isTrue();
        assertThat(store.existsForOperation(UUID.randomUUID())).isFalse();
        assertThat(store.findOwnedInvoice("in_"+id, r.customer(), "pi_"+id)).isEmpty();
        var changed = new BillingPlanCompensationStore.Reservation(id, r.approvalId(), id, r.customer(), r.subscription(), "pm_other", 777, "JPY", r.priceSnapshotHash());
        assertThat(store.reserve(changed)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CONFLICT);
        assertThat(store.bindFinalized(changed, "in_"+id, "pi_"+id)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CONFLICT);
        assertThat(store.bindFinalized(r, "in_"+id, "pi_"+id)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.bindFinalized(r, "in_"+id, "pi_"+id)).isEqualTo(BillingPlanCompensationStore.ReservationResult.REPLAY);
        assertThat(store.findOwnedInvoice("in_"+id, r.customer(), "pi_"+id))
                .contains(new BillingPlanCompensationStore.OwnedInvoice(UUID.fromString(id), "WAITING_PAYMENT"));
        assertThat(store.findOwnedInvoice("in_"+id, "cus_other", "pi_"+id)).isEmpty();
        assertThat(store.findOwnedInvoice("in_"+id, r.customer(), "pi_other")).isEmpty();
        assertThat(store.findOwnedInvoice("IN_"+id, r.customer(), "pi_"+id)).isEmpty();
        assertThat(store.bindFinalized(r, "in_other", "pi_"+id)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CONFLICT);
    }
    @Test void 契約更新と切替成功CASは同じトランザクションで戻せる() {
        var store = new BillingPlanCompensationStore(jdbc);
        String id = UUID.randomUUID().toString(); var r = reservation(id);
        assertThat(store.reserve(r)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.bindFinalized(r, "in_"+id, "pi_"+id)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.claimPaymentDispatch(id, r.payKey())).isTrue();
        assertThat(store.recordPaid(id, "evt_"+id, id, r.customer(), r.subscription(), "in_"+id, "pi_"+id, r.paymentMethod(), 777, "JPY")).isTrue();
        assertThat(store.startSwitch(id, "switch_"+id)).isTrue();
        var tx = new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            assertThat(store.switchApplied(id, "switch_wrong")).isFalse();
            assertThat(store.switchApplied(id, "switch_"+id)).isTrue();
            status.setRollbackOnly();
        });
        assertThat(store.read(id).state()).isEqualTo("SWITCH_CALLING");
        tx.executeWithoutResult(status -> assertThat(store.switchApplied(id, "switch_"+id)).isTrue());
        assertThat(store.read(id).state()).isEqualTo("SWITCH_APPLIED");
        assertThat(store.switchUnknown(id, "switch_"+id)).isFalse();
        assertThat(store.startRefund(id, "refund_"+id)).isFalse();

        String other = UUID.randomUUID().toString(); var otherReservation = reservation(other);
        assertThat(store.reserve(otherReservation)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.bindFinalized(otherReservation, "in_"+other, "pi_"+other)).isEqualTo(BillingPlanCompensationStore.ReservationResult.CREATED);
        assertThat(store.claimPaymentDispatch(other, otherReservation.payKey())).isTrue();
        assertThat(store.recordPaid(other, "evt_"+other, other, otherReservation.customer(), otherReservation.subscription(),
                "in_"+other, "pi_"+other, otherReservation.paymentMethod(), 777, "JPY")).isTrue();
        assertThat(store.startSwitch(other, "switch_"+other)).isTrue();
        assertThat(store.switchUnknown(other, "switch_"+other)).isTrue();
        tx.executeWithoutResult(status -> assertThat(store.switchApplied(other, "switch_"+other)).isTrue());
        assertThat(store.read(other).state()).isEqualTo("SWITCH_APPLIED");
    }
    private BillingPlanCompensationStore.Reservation reservation(String id) {
        return new BillingPlanCompensationStore.Reservation(id, UUID.randomUUID().toString(), id,
                "cus_"+id, "sub_"+id, "pm_"+id, 777, "JPY", "a".repeat(64));
    }
}
