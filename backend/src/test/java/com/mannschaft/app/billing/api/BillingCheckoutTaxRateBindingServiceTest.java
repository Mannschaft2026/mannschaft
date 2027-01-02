package com.mannschaft.app.billing.api;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BillingCheckoutTaxRateBindingServiceTest {
    @Test void 見積所有者と版が一致するときだけ税率を固定し別の税率への差替えを拒否する() {
        var rows = mock(BillingQuoteJpaRepository.class);
        var service = new BillingCheckoutTaxRateBindingService(rows, Clock.fixed(Instant.parse("2026-12-20T00:00:00Z"), ZoneOffset.UTC));
        UUID id = UUID.randomUUID();
        var quote = BillingQuoteEntity.builder().actorId(9L).version(4L).expiresAt(Instant.parse("2026-12-21T00:00:00Z")).build();
        when(rows.findByIdForUpdate(id)).thenReturn(Optional.of(quote));
        assertThatThrownBy(() -> service.bind(id, 8, 4, "txr_one")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> service.bind(id, 9, 3, "txr_one")).isInstanceOf(RuntimeException.class);
        assertThat(quote.getStripeTaxRateRef()).isNull();
        service.bind(id, 9, 4, "txr_one");
        assertThat(quote.getVersion()).isEqualTo(5);
        service.bind(id, 9, 5, "txr_one");
        assertThatThrownBy(() -> service.bind(id, 9, 5, "txr_other")).isInstanceOf(RuntimeException.class);
        assertThat(quote.getStripeTaxRateRef()).isEqualTo("txr_one");
    }
}
