package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.api.dto.BillingPriceReconcileHoldResponse;
import com.mannschaft.app.billing.api.dto.BillingPriceReconcileHoldsResponse;
import com.mannschaft.app.common.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authorization.method.AuthorizationManagerBeforeMethodInterceptor;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.test.context.TestSecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** URL・役割・JSON と十進文字列を HTTP 境界で検証する。 */
class BillingPriceReconcileAdminControllerTest {
    private static final String PATH = "/api/v1/system-admin/billing/price-reconcile";
    private static final UUID ID = UUID.fromString("01999d74-5130-7000-8000-000000002355");
    private final BillingPriceReconcileAdminService service = mock(BillingPriceReconcileAdminService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ProxyFactory proxy = new ProxyFactory(new BillingPriceReconcileAdminController(service));
        proxy.setProxyTargetClass(true);
        // Exercise the controller annotations with the real method authorization interceptor.
        proxy.addAdvisor(AuthorizationManagerBeforeMethodInterceptor.preAuthorize());
        mvc = MockMvcBuilders.standaloneSetup(proxy.getProxy())
                .setControllerAdvice(new GlobalExceptionHandler(new StaticMessageSource()))
                .build();
    }

    @AfterEach
    void clearAuthentication() {
        TestSecurityContextHolder.clearContext();
    }

    private static void signInAs(String role) {
        TestSecurityContextHolder.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                "11", null, AuthorityUtils.createAuthorityList("ROLE_" + role)));
    }

    @Test
    void listsOnlyStoredDataWithTheExactContractFilter() throws Exception {
        signInAs("SYSTEM_ADMIN");
        given(service.list(ID, 0, 20)).willReturn(BillingPriceReconcileHoldsResponse.builder()
                .items(List.of(BillingPriceReconcileHoldResponse.builder().contractId(ID)
                        .expectedUnitAmount("1234.5").currency("JPY").reason("ITEM_MISMATCH").build()))
                .page(0).size(20).total(1).build());
        mvc.perform(get(PATH + "/holds").param("contractId", ID.toString()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.items[0].contractId").value(ID.toString()))
                .andExpect(jsonPath("$.data.items[0].expectedUnitAmount").value("1234.5"))
                .andExpect(jsonPath("$.data.items[0].status").doesNotExist())
                .andExpect(jsonPath("$.data.total").value(1));
        verify(service).list(ID, 0, 20);
    }

    @Test
    void postReturnsAnUnverifiedResultWithoutClaimingRecovery() throws Exception {
        signInAs("SYSTEM_ADMIN");
        given(service.reconcile(ID)).willReturn(BillingPriceReconcileHoldResponse.builder()
                .contractId(ID).status("UNVERIFIED").reason("ITEM_MISMATCH").build());
        mvc.perform(post(PATH + "/" + ID + "/reconcile"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("UNVERIFIED"))
                .andExpect(jsonPath("$.data.reason").value("ITEM_MISMATCH"));
    }

    @Test
    void tenantAdministratorCannotReadOrReconcile() throws Exception {
        signInAs("ADMIN");
        mvc.perform(get(PATH + "/holds")).andExpect(status().isForbidden());
        mvc.perform(post(PATH + "/" + ID + "/reconcile")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void memberCannotReadOrReconcile() throws Exception {
        signInAs("MEMBER");
        mvc.perform(get(PATH + "/holds")).andExpect(status().isForbidden());
        mvc.perform(post(PATH + "/" + ID + "/reconcile")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    void malformedContractDoesNotReachTheService() throws Exception {
        signInAs("SYSTEM_ADMIN");
        mvc.perform(get(PATH + "/holds").param("contractId", "not-a-uuid")).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}
