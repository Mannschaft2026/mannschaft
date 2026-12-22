package com.mannschaft.app.billing.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.BillingScopePriceReconcileHoldsResponse;
import com.mannschaft.app.billing.api.dto.BillingScopePriceReconcileResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.support.StaticMessageSource;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.authorization.method.AuthorizationManagerBeforeMethodInterceptor;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.test.context.TestSecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.time.Instant;
import java.util.UUID;
import java.util.List;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class BillingScopePriceReconcileControllerTest {
    static final String PATH="/api/v1/me/billing/scopes/TEAM/42/price-reconcile";
    static final UUID ID=UUID.fromString("01999d74-5130-7000-8000-000000002355");
    private final BillingScopePriceReconcileService service = mock(BillingScopePriceReconcileService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ProxyFactory proxy = new ProxyFactory(new BillingScopePriceReconcileController(service));
        proxy.setProxyTargetClass(true);
        // Exercise the controller annotations with the real method authorization interceptor.
        proxy.addAdvisor(AuthorizationManagerBeforeMethodInterceptor.preAuthorize());
        mvc = MockMvcBuilders.standaloneSetup(proxy.getProxy())
                .setControllerAdvice(new GlobalExceptionHandler(new StaticMessageSource()))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(
                        new ObjectMapper().findAndRegisterModules().disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)))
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
    void listUsesAuthorizedScopeAndExposesOnlyStoredAmounts() throws Exception {
        signInAs("ADMIN");
        given(service.list(11,EntitlementScopeKind.TEAM,42L,0,20))
                .willReturn(BillingScopePriceReconcileHoldsResponse.builder().items(List.of(
                        BillingScopePriceReconcileResponse.builder().contractId(ID).scopeKind("TEAM").scopeId(42L)
                                .expectedUnitAmount("1000").reason("ITEM_MISMATCH").build()))
                        .page(0).size(20).total(1).build());
        mvc.perform(get(PATH+"/holds")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].contractId").value(ID.toString()))
                .andExpect(jsonPath("$.data.items[0].expectedUnitAmount").value("1000"))
                .andExpect(jsonPath("$.data.items[0].observedUnitAmount").doesNotExist())
                .andExpect(jsonPath("$.data.total").value(1));
    }

    @Test
    void detailReturnsScopeAndReadOnlyObservation() throws Exception {
        signInAs("ADMIN");
        given(service.detail(11,EntitlementScopeKind.TEAM,42L,ID)).willReturn(BillingScopePriceReconcileResponse.builder()
                .contractId(ID).scopeKind("TEAM").scopeId(42L).expectedUnitAmount("1000")
                .observedUnitAmount("1200.5").observedCurrency("JPY").observedAt(Instant.parse("2026-12-21T00:00:00Z"))
                .status("HELD").build());
        mvc.perform(get(PATH+"/"+ID)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.scopeKind").value("TEAM"))
                .andExpect(jsonPath("$.data.observedUnitAmount").value("1200.5"))
                .andExpect(jsonPath("$.data.observedAt").value("2026-12-21T00:00:00Z"))
                .andExpect(jsonPath("$.data.stripePriceRef").doesNotExist());
    }
    @Test
    void organizationUsesItsOwnScopeId() throws Exception {
        signInAs("ADMIN");
        given(service.detail(11,EntitlementScopeKind.ORG,77L,ID)).willReturn(BillingScopePriceReconcileResponse.builder()
                .contractId(ID).scopeKind("ORG").scopeId(77L).status("UNVERIFIED").build());
        mvc.perform(get("/api/v1/me/billing/scopes/ORG/77/price-reconcile/"+ID))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.scopeKind").value("ORG"))
                .andExpect(jsonPath("$.data.scopeId").value(77)).andExpect(jsonPath("$.data.status").value("UNVERIFIED"));
    }
    @Test
    void systemAdminWhoIsAScopeMemberWithoutBillingPermissionIsForbidden() throws Exception {
        signInAs("SYSTEM_ADMIN");
        given(service.reconcile(11,EntitlementScopeKind.TEAM,42L,ID))
                .willThrow(new BusinessException(EntitlementErrorCode.SCOPE_FORBIDDEN));
        mvc.perform(post(PATH+"/"+ID+"/reconcile")).andExpect(status().isForbidden());
    }
    @Test
    void contractFromAnotherScopeIsNotFound() throws Exception {
        signInAs("ADMIN");
        given(service.detail(11,EntitlementScopeKind.TEAM,42L,ID))
                .willThrow(new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        mvc.perform(get(PATH+"/"+ID)).andExpect(status().isNotFound());
    }
    @Test
    void anonymousCannotUseTheEndpoint() throws Exception {
        TestSecurityContextHolder.setAuthentication(new AnonymousAuthenticationToken(
                "test", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        mvc.perform(get(PATH+"/holds")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }
}
