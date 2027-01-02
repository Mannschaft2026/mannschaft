package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.util.SessionHashUtil;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class CampaignPurchaseApprovalControllerTest {
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }
    @Test void 全段階が同じ本人と購入の正本から束縛を再構成する() {
        var purchases=mock(CampaignCheckoutService.class); var approvals=mock(PaymentApprovalService.class);
        var limit=mock(PaymentApprovalRateLimit.class); var controller=new CampaignPurchaseApprovalController(purchases,approvals,limit);
        var id=UUID.randomUUID(); var approval=UUID.randomUUID(); String jti="campaign-test";
        var auth=new UsernamePasswordAuthenticationToken("42",null,List.of(new SimpleGrantedAuthority("ROLE_USER")));
        auth.setDetails(Map.of("jti",jti)); SecurityContextHolder.getContext().setAuthentication(auth);
        var request=new MockHttpServletRequest(); request.setAttribute(VerifiedAccessToken.REQUEST_ATTRIBUTE,new VerifiedAccessToken(42L,jti,2_000_000_000L));
        var actor=new PaymentApprovalActor(42L,SessionHashUtil.hash(jti));
        var binding=new PaymentApprovalStore.Binding("42",actor.sessionHash(),"CAMPAIGN_PURCHASE","USER:42",id.toString(),777L,"JPY","snapshot","pm_test");
        when(purchases.confirmationBinding(actor,id)).thenReturn(binding); when(approvals.prepare(binding)).thenReturn(approval);
        controller.prepare(id,request);
        controller.begin(id,new CampaignPurchaseApprovalController.ApprovalRequest(approval),request);
        controller.complete(id,new CampaignPurchaseApprovalController.PasskeyRequest(approval,null),request);
        controller.send(id,new CampaignPurchaseApprovalController.ApprovalRequest(approval),request);
        controller.verify(id,new CampaignPurchaseApprovalController.EmailRequest(approval,"123456"),request);
        verify(purchases,times(5)).confirmationBinding(actor,id); verify(limit,times(5)).check(request,actor);
        verify(approvals).prepare(binding); verify(approvals).beginPasskey(approval,binding);
        verify(approvals).completePasskey(approval,binding,null); verify(approvals).sendEmail(approval,binding);
        verify(approvals).verifyEmail(approval,binding,"123456");
    }
    @Test void 署名済み本人がない要求は承認へ進めない() {
        var purchases=mock(CampaignCheckoutService.class); var approvals=mock(PaymentApprovalService.class);
        var limit=mock(PaymentApprovalRateLimit.class); var controller=new CampaignPurchaseApprovalController(purchases,approvals,limit);
        assertThatThrownBy(() -> controller.prepare(UUID.randomUUID(),new MockHttpServletRequest())).isInstanceOf(BusinessException.class);
        verifyNoInteractions(purchases,approvals,limit);
    }
}
