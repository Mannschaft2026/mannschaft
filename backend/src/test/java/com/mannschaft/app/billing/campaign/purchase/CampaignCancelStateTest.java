package com.mannschaft.app.billing.campaign.purchase;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class CampaignCancelStateTest {
    @Test
    void 同じ操作だけが取消を確認できる() {
        var purchase = CampaignPurchaseEntity.builder().build();
        var operation = UUID.randomUUID();
        var now = Instant.parse("2026-12-01T00:00:00Z");
        assertThatThrownBy(() -> purchase.confirmCancel(now)).isInstanceOf(IllegalStateException.class);
        purchase.startCancel(now, operation);
        assertThatThrownBy(() -> purchase.startCancel(now, UUID.randomUUID()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(purchase.getCancelOperationId()).isEqualTo(operation);
        assertThat(purchase.getCancelConfirmedAt()).isNull();
        purchase.confirmCancel(now.plusSeconds(1));
        assertThat(purchase.getCancelConfirmedAt()).isEqualTo(now.plusSeconds(1));
    }
}
