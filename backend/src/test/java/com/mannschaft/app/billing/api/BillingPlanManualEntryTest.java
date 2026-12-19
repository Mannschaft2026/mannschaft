package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.*;
import com.mannschaft.app.billing.api.dto.BillingPlanChangeRequest;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.payment.stripe.StripePaymentProvider.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingPlanManualEntryTest {
    @Test void 未承認や消費済み承認は請求書を起票しない() {
        var approval=mock(BillingPlanApprovalService.class); var approvals=mock(PaymentApprovalService.class);
        var gateway=mock(BillingPlanChangeGateway.class); var prep=mock(BillingManualPlanInvoicePreparationService.class);
        var send=mock(BillingManualPlanInvoiceDispatchService.class); var actor=new PaymentApprovalActor(42L,"a".repeat(64));
        var service=service(approval,approvals,gateway,prep,send); var id=UUID.randomUUID();
        var request=new BillingPlanChangeRequest(id,1L,UUID.randomUUID());
        assertThatThrownBy(() -> service.changeWithManualInvoice(42,id,request,"key","{}",null)).isInstanceOf(BusinessException.class);
        var binding=new PaymentApprovalStore.Binding("42", "a".repeat(64), "BILLING_PLAN_CHANGE", "USER:42", id.toString(), 777L, "JPY", "contents", "pm_1");
        when(approval.resolve(actor,id,id)).thenReturn(new BillingPlanApprovalService.Resolved(binding,details(id,777)));
        doThrow(new IllegalStateException("already consumed")).when(approvals).consume(request.transactionId(),binding);
        assertThatThrownBy(() -> service.changeWithManualInvoice(42,id,request,"key","{}",actor)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(prep,send,gateway);
    }
    @Test void sealは承認済み内容の変化を検出する() throws Exception {
        var mapper=new ObjectMapper().findAndRegisterModules(); var id=UUID.randomUUID();
        var service=service(mock(BillingPlanApprovalService.class),mock(PaymentApprovalService.class),mock(BillingPlanChangeGateway.class),
                mock(BillingManualPlanInvoicePreparationService.class),mock(BillingManualPlanInvoiceDispatchService.class));
        var first=details(id,777); var saved=mapper.readValue(mapper.writeValueAsString(first),BillingPlanApprovalService.Details.class);
        String seal=ReflectionTestUtils.invokeMethod(service,"detailsSeal",first);
        assertThat((String)ReflectionTestUtils.invokeMethod(service,"detailsSeal",saved)).isEqualTo(seal);
        assertThat((String)ReflectionTestUtils.invokeMethod(service,"detailsSeal",details(id,778))).isNotEqualTo(seal);
    }
    private BillingPlanChangeService service(BillingPlanApprovalService approval,PaymentApprovalService approvals,
            BillingPlanChangeGateway gateway,BillingManualPlanInvoicePreparationService prep,BillingManualPlanInvoiceDispatchService send) {
        var s=new BillingPlanChangeService(mock(BillingChangePreviewRepository.class),mock(BillingContractChangeRepository.class),
            mock(BillingContractRepository.class),mock(BillingPriceBandVersionRepository.class),mock(BillingAccessGuard.class),
            mock(ScopeMemberCountService.class),mock(BillingContractOperationSagaService.class),gateway,new ObjectMapper().findAndRegisterModules(),
            Clock.systemUTC(),mock(com.mannschaft.app.auth.service.AuditLogService.class),approval,approvals,
            mock(org.springframework.transaction.PlatformTransactionManager.class));
        ReflectionTestUtils.setField(s,"manualPreparation",prep); ReflectionTestUtils.setField(s,"manualDispatch",send);
        ReflectionTestUtils.setField(s,"entityManager",mock(jakarta.persistence.EntityManager.class)); return s;
    }
    private BillingPlanApprovalService.Details details(UUID id,long amount) {
        var start=Instant.parse("2026-12-01T00:00:00Z"); var end=start.plusSeconds(2592000);
        var line=new InvoicePreviewLine("jpy",amount,707L,1L,start.getEpochSecond(),end.getEpochSecond(),true,"subscription","price_new","Upgrade");
        var next=new FutureInvoicePreview("jpy",3300L,3000L,300L,start.getEpochSecond(),end.getEpochSecond(),List.of(line));
        return new BillingPlanApprovalService.Details(id,id,1L,"BASIC","FULL",id,id,"price_new",1200L,3300L,amount,"JPY",707L,70L,
                "税",1000,start,end,List.of(line),next,"{}",id,start,end,start,1,42L,id,"cus_1","sub_1","pm_1","visa","0042");
    }
}
