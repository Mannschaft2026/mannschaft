package com.mannschaft.app.notification.credit;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.*;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.notification.credit.controller.NotificationCreditController;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPackageRepository;
import com.mannschaft.app.notification.credit.service.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 実HTTPバインドと実アダプターで、旧Checkoutの無承認呼出しを副作用前に遮断する。 */
@ExtendWith(MockitoExtension.class)
class NotificationCreditApprovalHttpTest {
    private static final String ROOT = "/api/v1/organizations/10/notification-credits";
    @Mock private NotificationCreditService credits;
    @Mock private NotificationCreditCheckoutService checkout;
    @Mock private NotificationCreditPaymentMode mode;
    @Mock private AccessControlService access;
    @Mock private ExtendedScopeGate gate;
    @Mock private NotificationCreditPackageRepository packages;
    @Mock private PaymentApprovalStore store;
    @Mock private AuthWebAuthnService passkey;
    @Mock private MfaEmailOtpService email;
    @Mock private UserRepository users;
    private MockMvc mvc;

    @BeforeEach
    void prepare() {
        var approvals = new PaymentApprovalService(store, passkey, email, users);
        var adapter = new NotificationCreditApprovalService(packages, approvals, access, gate, checkout, mode, null);
        mvc = MockMvcBuilders.standaloneSetup(new NotificationCreditController(credits, adapter, access))
                .setControllerAdvice(new GlobalExceptionHandler(new StaticMessageSource())).build();
        var auth = new UsernamePasswordAuthenticationToken("1", "", List.of());
        auth.setDetails(Map.of("jti", "payment-http-session"));
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private void allow() {
        given(gate.isOpen()).willReturn(true);
        given(access.isAdmin(1L, 10L, "ORGANIZATION")).willReturn(true);
        var pkg = NotificationCreditPackageEntity.builder().name("標準").priceJpy(BigDecimal.valueOf(1000))
                .credits(100L).stripePriceId("price_test").isActive(true).build();
        ReflectionTestUtils.setField(pkg, "id", 20L);
        given(packages.findById(20L)).willReturn(Optional.of(pkg));
    }

    @Test
    void 準備のHTTP応答はUUIDとサーバー価格を返す() throws Exception {
        allow();
        given(store.create(anyString(), any())).willReturn(true);
        mvc.perform(post(ROOT + "/approvals/prepare").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":20}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.transactionId").isString())
                .andExpect(jsonPath("$.data.organizationId").value(10))
                .andExpect(jsonPath("$.data.amount").value(1000))
                .andExpect(jsonPath("$.data.currency").value("JPY"))
                .andExpect(jsonPath("$.data.credits").value(100))
                .andExpect(jsonPath("$.data.stripePriceId").value("price_test"));
        verifyNoInteractions(checkout);
    }

    @Test
    void packageIdのみの旧Checkoutは409でStripe入口に到達しない() throws Exception {
        allow();
        mvc.perform(post(ROOT + "/checkout").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":20}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("PAYMENT_APPROVAL_001"));
        verifyNoInteractions(checkout, store, passkey, email);
    }

    @Test
    void 組織権限なしは準備を拒否する() throws Exception {
        given(gate.isOpen()).willReturn(true);
        mvc.perform(post(ROOT + "/approvals/prepare").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":20}"))
                .andExpect(status().isForbidden());
        verifyNoInteractions(packages, store, checkout);
    }

    @Test
    void 不正UUIDと不完全なコードはバインド時に拒否する() throws Exception {
        mvc.perform(post(ROOT + "/approvals/email/send").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":20,\"transactionId\":\"invalid\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(ROOT + "/approvals/email/verify").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":20,\"transactionId\":\"00000000-0000-0000-0000-000000000001\",\"code\":\"12\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(packages, store, checkout, gate);
    }
}
