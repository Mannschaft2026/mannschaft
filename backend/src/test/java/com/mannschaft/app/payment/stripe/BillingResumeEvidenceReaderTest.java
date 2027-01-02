package com.mannschaft.app.payment.stripe;

import com.stripe.model.Subscription;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class BillingResumeEvidenceReaderTest {
    @Test void 一回のSubscription取得から同じ操作と撤回済みの証拠だけ返す() throws Exception {
        UUID operation = UUID.randomUUID();
        Subscription subscription = new Subscription();
        subscription.setId("sub_test"); subscription.setCustomer("cus_test");
        subscription.setStatus("active"); subscription.setCancelAtPeriodEnd(false);
        subscription.setCurrentPeriodEnd(2000L);
        subscription.setMetadata(Map.of("billingOperationId", operation.toString()));
        AtomicInteger reads = new AtomicInteger();
        var reader = new BillingResumeEvidenceReader(id -> { reads.incrementAndGet(); return subscription; });
        assertThat(reader.read("sub_test", "cus_test", operation)).hasValueSatisfying(value ->
                assertThat(value.periodEnd()).isEqualTo(2000L));
        assertThat(reads).hasValue(1);
        assertThat(reader.read("sub_test", "cus_other", operation)).isEmpty();
        assertThat(reader.read("sub_other", "cus_test", operation)).isEmpty();
        assertThat(reader.read("sub_test", "cus_test", UUID.randomUUID())).isEmpty();
        subscription.setCancelAtPeriodEnd(true);
        assertThat(reader.read("sub_test", "cus_test", operation)).isEmpty();
        subscription.setCancelAtPeriodEnd(false); subscription.setStatus("canceled");
        assertThat(reader.read("sub_test", "cus_test", operation)).isEmpty();
        subscription.setStatus("active"); subscription.setCurrentPeriodEnd(null);
        assertThat(reader.read("sub_test", "cus_test", operation)).isEmpty();
    }

    @Test void 引継ぎ承認の証拠は他操作のメタデータを流用しない() throws Exception {
        UUID approvalId = UUID.randomUUID();
        Subscription subscription = new Subscription();
        subscription.setId("sub_test");
        subscription.setCustomer("cus_test");
        subscription.setStatus("active");
        subscription.setCancelAtPeriodEnd(false);
        subscription.setCurrentPeriodEnd(2000L);
        subscription.setMetadata(Map.of("billingOperationId", approvalId.toString()));
        var reader = new BillingResumeEvidenceReader(id -> subscription);
        String key = "billingHandoverRevertApprovalId";
        assertThat(reader.read("sub_test", "cus_test", approvalId, key)).isEmpty();
        subscription.setMetadata(Map.of(key, approvalId.toString()));
        assertThat(reader.read("sub_test", "cus_test", approvalId, key)).isPresent();
        subscription.setCancelAtPeriodEnd(true);
        assertThat(reader.read("sub_test", "cus_test", approvalId, key)).isEmpty();
        assertThat(reader.read("sub_test", "cus_other", approvalId, key)).isEmpty();
    }
}
