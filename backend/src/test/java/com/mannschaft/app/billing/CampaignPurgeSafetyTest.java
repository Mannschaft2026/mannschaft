package com.mannschaft.app.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseEntity;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.billing.campaign.stripe.CampaignStripeSchedule;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class CampaignPurgeSafetyTest {
    @Test
    void 未確定購入があれば外部停止未確認として保留する() {
        var purchases = mock(CampaignPurchaseRepository.class);
        var stripe = mock(CampaignStripeSchedule.class);
        var service = new CampaignPreStartCancelService(purchases, mock(BillingContractRepository.class),
                mock(BillingContractOperationSagaService.class), mock(BillingContractOperationRepository.class),
                mock(BillingContractCancelService.class), mock(BillingContractService.class), stripe, mock(TransactionTemplate.class), Clock.systemUTC());
        when(purchases.findByScopeKindAndScopeId("USER", 9L)).thenReturn(List.of(
                CampaignPurchaseEntity.builder().status("CONFIRMED").build()));
        assertThat(service.cancelUserSchedulesForPurge(9L)).isFalse();
        verifyNoInteractions(stripe);
    }

    @Test
    void 開始前scheduleは停止を確認して初めて成功する() throws Exception {
        var purchases = mock(CampaignPurchaseRepository.class);
        var contracts = mock(BillingContractRepository.class);
        var stripe = mock(CampaignStripeSchedule.class);
        var service = new CampaignPreStartCancelService(purchases, contracts,
                mock(BillingContractOperationSagaService.class), mock(BillingContractOperationRepository.class),
                mock(BillingContractCancelService.class), mock(BillingContractService.class), stripe, mock(TransactionTemplate.class), Clock.systemUTC());
        var id = UUID.randomUUID();
        var purchase = CampaignPurchaseEntity.builder().status("APPLIED").contractId(id).stripeScheduleId("sched").build();
        var contract = BillingContractEntity.builder().scopeKind(EntitlementScopeKind.USER).scopeId(9L).pspCustomerRef("cus").build();
        var before = new CampaignStripeSchedule.ScheduleFacts("sched", "cus", "not_started", null, false, java.util.Map.of());
        var after = new CampaignStripeSchedule.ScheduleFacts("sched", "cus", "canceled", null, false, java.util.Map.of());
        when(purchases.findByScopeKindAndScopeId("USER", 9L)).thenReturn(List.of(purchase));
        when(contracts.findByIdAndDeletedAtIsNull(id)).thenReturn(Optional.of(contract));
        when(stripe.retrieveSchedule("sched")).thenReturn(before);
        when(stripe.cancelForPurge(eq("sched"), eq("cus"), anyString())).thenReturn(after);
        assertThat(service.cancelUserSchedulesForPurge(9L)).isTrue();
    }
}
