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
    @Test void 同一証跡と同一試行だけをCASし不明中は返金しない() {
        var store = new BillingPlanCompensationStore(jdbc);
        String id = UUID.randomUUID().toString();
        store.create(id, "contract_"+id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY");
        assertThat(store.recordPaid(id, "evt_"+id, "contract_"+id, "cus_"+id, "sub_"+id, "in_wrong", "pi_"+id, "pm_"+id, 777, "JPY")).isFalse();
        assertThat(store.recordPaid(id, "evt_"+id, "contract_"+id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY")).isTrue();
        assertThat(store.recordPaid(id, "evt_"+id, "contract_"+id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY")).isFalse();
        assertThat(store.startSwitch(id, "switch_"+id)).isTrue();
        assertThat(store.startSwitch(id, "switch_other")).isFalse();
        assertThat(store.startRefund(id, "refund_"+id)).isFalse();
        assertThat(store.switchUnknown(id, "switch_"+id)).isTrue();
        assertThat(store.startRefund(id, "refund_"+id)).isFalse();
        assertThat(store.switchImpossible(id, "switch_other")).isFalse();
        assertThat(store.switchImpossible(id, "switch_"+id)).isTrue();
        assertThat(store.startRefund(id, "refund_"+id)).isTrue();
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
        store.create(id, "contract_"+id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY");
        assertThat(store.recordPaid(id, "evt_"+id, "contract_"+id, "cus_"+id, "sub_"+id, "in_"+id, "pi_"+id, "pm_"+id, 777, "JPY")).isTrue();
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
}
