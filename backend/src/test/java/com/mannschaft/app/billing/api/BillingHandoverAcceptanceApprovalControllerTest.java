package com.mannschaft.app.billing.api;

import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.auth.service.PaymentApprovalRateLimit;
import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.util.SessionHashUtil;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingHandoverAcceptanceApprovalControllerTest {
    private final BillingHandoverAcceptanceApprovalService acceptance =
            mock(BillingHandoverAcceptanceApprovalService.class);
    private final PaymentApprovalService approvals = mock(PaymentApprovalService.class);
    private final PaymentApprovalRateLimit limits = mock(PaymentApprovalRateLimit.class);
    private final BillingHandoverAcceptanceApprovalController controller =
            new BillingHandoverAcceptanceApprovalController(acceptance, approvals, limits);

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void 承認枠を使い切っても引継ぎ状態を照会できるが承認の準備は制限される() {
        long userId = 42L;
        long scopeId = 7L;
        UUID handoverId = UUID.randomUUID();
        String jti = "handover-test";
        var auth = new UsernamePasswordAuthenticationToken(Long.toString(userId), null,
                List.of(new SimpleGrantedAuthority("ROLE_USER")));
        auth.setDetails(Map.of("jti", jti));
        SecurityContextHolder.getContext().setAuthentication(auth);
        var request = mock(HttpServletRequest.class);
        when(request.getAttribute(VerifiedAccessToken.REQUEST_ATTRIBUTE))
                .thenReturn(new VerifiedAccessToken(userId, jti, 2000000000L));
        var actor = new PaymentApprovalActor(userId, SessionHashUtil.hash(jti));
        var state = new BillingHandoverAcceptanceApprovalService.State("PAID", null);
        when(acceptance.state(EntitlementScopeKind.ORG, scopeId, handoverId, actor)).thenReturn(state);

        assertThat(controller.state("organizations", scopeId, handoverId, request).getData()).isEqualTo(state);
        verifyNoInteractions(limits);

        doThrow(new BusinessException(AuthErrorCode.AUTH_044)).when(limits).check(request, actor);
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> controller.prepare("organizations", scopeId, handoverId, request))
                .satisfies(error -> assertThat(error.getErrorCode()).isEqualTo(AuthErrorCode.AUTH_044));
        verifyNoInteractions(approvals);
    }

    @Test
    void 署名済みセッションがなければ状態照会を拒否する() {
        var request = mock(HttpServletRequest.class);
        assertThatExceptionOfType(BusinessException.class)
                .isThrownBy(() -> controller.state("organizations", 7L, UUID.randomUUID(), request))
                .satisfies(error -> assertThat(error.getErrorCode()).isEqualTo(PaymentApprovalErrorCode.REQUIRED));
        verifyNoInteractions(acceptance, approvals, limits);
    }
}
