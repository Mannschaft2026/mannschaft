package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.FutureInvoicePreview;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.InvoicePreviewLine;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class BillingPlanApprovalSnapshotTest {
    @Test void 予約トランザクションで承認内容を保存し同じ内容を取り戻す() {
        var attempts = mock(BillingPlanApprovalAttemptRepository.class);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var service = new BillingPlanApprovalService(null, null, null, null, null, null, null, null, attempts, mapper, Clock.systemUTC());
        UUID id=UUID.randomUUID(), approval=UUID.randomUUID(), change=UUID.randomUUID();
        var actor=new PaymentApprovalActor(42L, "a".repeat(64));
        Instant start=Instant.parse("2026-12-01T00:00:00Z"), end=start.plusSeconds(2592000);
        var line=new InvoicePreviewLine("jpy", 777L, 707L, 1L, start.getEpochSecond(), end.getEpochSecond(), true, "subscription", "price_new", "Upgrade");
        var next=new FutureInvoicePreview("jpy", 3300L, 3000L, 300L, start.getEpochSecond(), end.getEpochSecond(), List.of(line));
        var details=new BillingPlanApprovalService.Details(id,id,1L,"BASIC","FULL",id,id,"price_new",1200,3300,777,
                "JPY",707,70,"税",1000,start,end,List.of(line),next,"{}",id,start,end,start,1,42L,id,"cus_1","sub_1","pm_1","visa","0042");
        assertThatThrownBy(() -> service.record(actor, approval, id, id, change, details)).isInstanceOf(IllegalStateException.class);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try { service.record(actor, approval, id, id, change, details); }
        finally { TransactionSynchronizationManager.setActualTransactionActive(false); }
        var captor=org.mockito.ArgumentCaptor.forClass(BillingPlanApprovalAttemptEntity.class);
        verify(attempts).saveAndFlush(captor.capture());
        var stored=captor.getValue();
        assertThat(stored.getApprovedDetailsJson()).doesNotContain("client_secret", "https://", "4242424242424242");
        when(attempts.findByChangeId(change)).thenReturn(Optional.of(stored));
        assertThat(service.requireApprovedDetails(change)).isEqualTo(details);
        when(attempts.findByChangeId(change)).thenReturn(Optional.of(stored.toBuilder().contractId(UUID.randomUUID()).build()));
        assertThatThrownBy(() -> service.requireApprovedDetails(change)).isInstanceOf(BusinessException.class);
    }
    @Test void 旧行や壊れたスナップショットを承認済みとして使わない() {
        var attempts=mock(BillingPlanApprovalAttemptRepository.class);
        var service=new BillingPlanApprovalService(null,null,null,null,null,null,null,null,attempts,new ObjectMapper().findAndRegisterModules(),Clock.systemUTC());
        var id=UUID.randomUUID();
        when(attempts.findByChangeId(id)).thenReturn(Optional.of(BillingPlanApprovalAttemptEntity.builder().build()));
        assertThatThrownBy(() -> service.requireApprovedDetails(id)).isInstanceOf(BusinessException.class);
        when(attempts.findByChangeId(id)).thenReturn(Optional.of(BillingPlanApprovalAttemptEntity.builder().approvedDetailsJson("{broken").build()));
        assertThatThrownBy(() -> service.requireApprovedDetails(id)).isInstanceOf(BusinessException.class);
        for (String unsafe : List.of("https://example.invalid", "4242 4242 4242 4242", "pi_demo_secret_value")) {
            var json = "{\"description\":\"" + unsafe + "\"}";
            when(attempts.findByChangeId(id)).thenReturn(Optional.of(BillingPlanApprovalAttemptEntity.builder().approvedDetailsJson(json).build()));
            assertThatThrownBy(() -> service.requireApprovedDetails(id)).isInstanceOf(BusinessException.class);
        }
    }
}
