package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.billing.*;
import com.mannschaft.app.payment.stripe.StripeEnvironmentIdentifier;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingCheckoutApprovalBindingGateTest {
    @Test void 試験フラグはtest環境だけで有効になる() {
        var service=new BillingCheckoutApprovalService(null,null,null,null,null,null,null,null,null,null,
                new ObjectMapper(),Clock.systemUTC());
        ReflectionTestUtils.setField(service,"stripeEnvironment",StripeEnvironmentIdentifier.forTesting("test"));
        assertThat(service.approvedCheckoutTestEnabled()).isFalse();
        ReflectionTestUtils.setField(service,"approvedCheckoutTestEnabled",true);
        assertThat(service.approvedCheckoutTestEnabled()).isTrue();
        ReflectionTestUtils.setField(service,"stripeEnvironment",StripeEnvironmentIdentifier.forTesting("live"));
        assertThat(service.approvedCheckoutTestEnabled()).isFalse();
        ReflectionTestUtils.setField(service,"stripeEnvironment",StripeEnvironmentIdentifier.forTesting("unknown"));
        assertThat(service.approvedCheckoutTestEnabled()).isFalse();
    }
    @Test void testゲートでは準備と全後続の束縛が税率IDを含み差替えを拒否() throws Exception {
        var quotes=mock(BillingQuoteRepository.class); var guard=mock(BillingCheckoutAccessGuard.class);
        var customers=mock(BillingCheckoutCustomerRepository.class); var prices=mock(BillingCheckoutPriceRepository.class);
        var bands=mock(BillingPriceBandVersionRepository.class); var members=mock(ScopeMemberCountService.class);
        var approvals=mock(PaymentApprovalService.class); var rows=mock(BillingQuoteJpaRepository.class);
        var gateway=mock(BillingApprovedCheckoutStripeGateway.class); var taxBinding=mock(BillingCheckoutTaxRateBindingService.class);
        Instant now=Instant.parse("2026-12-01T00:00:00Z"); var zone=ZoneId.of("Asia/Tokyo");
        var start=LocalDate.ofInstant(now,zone).withDayOfMonth(1).atStartOfDay(zone).toInstant();
        var end=LocalDate.ofInstant(now,zone).withDayOfMonth(1).plusMonths(1).atStartOfDay(zone).toInstant();
        var id=UUID.randomUUID(); var customer=UUID.randomUUID(); var bandId=UUID.randomUUID(); var approval=UUID.randomUUID();
        var money=new BillingMoney("JPY",3300,3000,300,"消費税",1000);
        var q=new BillingQuoteSnapshot(id,42,EntitlementScopeKind.USER,42,customer,BillingProductKind.PLAN,"FULL",bandId,
                "price_fixed",null,money,money,"{}",start,end,now,null,"a".repeat(64),now.plusSeconds(600),null,1L);
        when(quotes.findById(id)).thenReturn(Optional.of(q)); when(members.countActiveMembers(EntitlementScopeKind.USER,42L)).thenReturn(1);
        when(customers.findScopeOwnedActive(EntitlementScopeKind.USER,42L,customer)).thenReturn(Optional.of(new BillingCheckoutCustomer(customer,EntitlementScopeKind.USER,42,"cus_fixed","ACTIVE")));
        when(prices.isExistingSellablePrice(bandId,"price_fixed")).thenReturn(true);
        var band=mock(BillingPriceBandVersionEntity.class); when(bands.findByIdAndDeletedAtIsNull(bandId)).thenReturn(Optional.of(band));
        when(band.getStatus()).thenReturn(BillingPriceVersionStatus.ACTIVE); when(band.getScopeKind()).thenReturn(EntitlementScopeKind.USER);
        when(band.getProductKind()).thenReturn(BillingProductKind.PLAN); when(band.getProductKey()).thenReturn("FULL");
        when(band.getCurrency()).thenReturn("JPY"); when(band.getAmountIncludingTax()).thenReturn(3300L);
        when(band.getAmountExcludingTax()).thenReturn(3000L); when(band.getTaxAmount()).thenReturn(300L);
        when(band.getMinMembers()).thenReturn(1); when(band.getMaxMembers()).thenReturn(null); when(band.getTaxNameSnapshot()).thenReturn("消費税");
        when(band.getTaxRateBasisPoints()).thenReturn(1000); when(band.getTaxMasterSnapshot()).thenReturn("{}");
        when(band.getStripePriceRef()).thenReturn("price_fixed"); var row=mock(BillingQuoteEntity.class);
        when(rows.findByIdAndDeletedAtIsNull(id)).thenReturn(Optional.of(row)); when(row.getActorId()).thenReturn(42L);
        when(row.getVersion()).thenReturn(1L); when(row.getStripeTaxRateRef()).thenReturn("txr_approved");
        when(gateway.resolveUniqueTaxRate("消費税",1000)).thenReturn("txr_approved");
        when(approvals.prepare(any())).thenReturn(approval);
        var service=new BillingCheckoutApprovalService(quotes,guard,customers,prices,bands,members,approvals,rows,gateway,taxBinding,
                new ObjectMapper().findAndRegisterModules(),Clock.fixed(now,zone));
        ReflectionTestUtils.setField(service,"approvedCheckoutTestEnabled",true);
        ReflectionTestUtils.setField(service,"stripeEnvironment",StripeEnvironmentIdentifier.forTesting("test"));
        assertThat(service.prepareForCurrentGate(42,"session",id).transactionId()).isEqualTo(approval);
        var captured=org.mockito.ArgumentCaptor.forClass(PaymentApprovalStore.ApprovalBinding.class);
        verify(approvals).prepare(captured.capture()); var binding=captured.getValue();
        assertThat(service.resolveForCurrentGate(42,"session",id).binding()).isEqualTo(binding);
        assertThat(service.resolveWithMemberCount(42,"session",id,true,EntitlementScopeKind.USER,42,1).binding()).isEqualTo(binding);
        service.requireConfirmed(42,"session",id,approval); verify(approvals).requireVerified(approval,binding);
        when(row.getStripeTaxRateRef()).thenReturn("txr_other");
        assertThat(service.resolveForCurrentGate(42,"session",id).binding()).isNotEqualTo(binding);
        doAnswer(inv -> { if (!binding.equals(inv.getArgument(1))) throw new IllegalStateException("binding mismatch"); return null; })
                .when(approvals).requireVerified(eq(approval),any());
        assertThatThrownBy(() -> service.requireConfirmed(42,"session",id,approval)).isInstanceOf(IllegalStateException.class);
    }
    @Test void 全チャレンジは共通ゲートの同じ束縛を使う() {
        var service=mock(BillingCheckoutApprovalService.class); var approvals=mock(PaymentApprovalService.class);
        var limit=mock(com.mannschaft.app.auth.service.PaymentApprovalRateLimit.class);
        var controller=new BillingCheckoutApprovalController(service,approvals,limit);
        var id=UUID.randomUUID(); var transaction=UUID.randomUUID(); String jti="checkout-gate";
        var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("42",null,
                List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_USER")));
        auth.setDetails(Map.of("jti",jti)); org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
        var request=new org.springframework.mock.web.MockHttpServletRequest();
        request.setAttribute(com.mannschaft.app.common.security.VerifiedAccessToken.REQUEST_ATTRIBUTE,
                new com.mannschaft.app.common.security.VerifiedAccessToken(42L,jti,2000000000L));
        String session=com.mannschaft.app.common.util.SessionHashUtil.hash(jti);
        var binding=new PaymentApprovalStore.Binding("42",session,"BILLING_CHECKOUT","USER:42",id.toString(),3300L,"JPY","tax-bound","STRIPE_CHECKOUT");
        when(service.resolveForCurrentGate(42,session,id)).thenReturn(new BillingCheckoutApprovalService.Resolved(null,null,binding));
        try {
            controller.prepare(new BillingCheckoutApprovalController.PrepareRequest(id),request);
            controller.begin(new BillingCheckoutApprovalController.ApprovalRequest(id,transaction),request);
            controller.complete(new BillingCheckoutApprovalController.PasskeyRequest(id,transaction,null),request);
            controller.send(new BillingCheckoutApprovalController.ApprovalRequest(id,transaction),request);
            controller.verify(new BillingCheckoutApprovalController.EmailRequest(id,transaction,"123456"),request);
            verify(service).prepareForCurrentGate(42,session,id);
            verify(service,times(4)).resolveForCurrentGate(42,session,id);
            verify(approvals).beginPasskey(transaction,binding);
            verify(approvals).completePasskey(transaction,binding,null);
            verify(approvals).sendEmail(transaction,binding);
            verify(approvals).verifyEmail(transaction,binding,"123456");
        } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }
    }
}
