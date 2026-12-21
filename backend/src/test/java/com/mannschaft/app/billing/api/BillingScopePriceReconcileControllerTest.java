package com.mannschaft.app.billing.api;

import com.mannschaft.app.advertising.operational.MethodSecurityTestConfig;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.api.dto.BillingScopePriceReconcileResponse;
import com.mannschaft.app.billing.api.dto.BillingScopePriceReconcileHoldsResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import java.time.Instant;
import java.util.UUID;
import java.util.List;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(BillingScopePriceReconcileController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(MethodSecurityTestConfig.class)
class BillingScopePriceReconcileControllerTest {
    static final String PATH="/api/v1/me/billing/scopes/TEAM/42/price-reconcile";
    static final UUID ID=UUID.fromString("01999d74-5130-7000-8000-000000002355");
    @Autowired MockMvc mvc;
    @MockitoBean BillingScopePriceReconcileService service;
    @MockitoBean AuthTokenService tokens;
    @MockitoBean UserLocaleCache locales;
    @MockitoBean ProxyInputConsentRepository consents;
    @MockitoBean ProxyInputContext proxy;

    @Test @WithMockUser(username="11",roles="ADMIN")
    void listUsesAuthorizedScopeAndExposesOnlyStoredAmounts() throws Exception {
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

    @Test @WithMockUser(username="11",roles="ADMIN")
    void detailReturnsScopeAndReadOnlyObservation() throws Exception {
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
    @Test @WithMockUser(username="11",roles="ADMIN")
    void organizationUsesItsOwnScopeId() throws Exception {
        given(service.detail(11,EntitlementScopeKind.ORG,77L,ID)).willReturn(BillingScopePriceReconcileResponse.builder()
                .contractId(ID).scopeKind("ORG").scopeId(77L).status("UNVERIFIED").build());
        mvc.perform(get("/api/v1/me/billing/scopes/ORG/77/price-reconcile/"+ID))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.scopeKind").value("ORG"))
                .andExpect(jsonPath("$.data.scopeId").value(77)).andExpect(jsonPath("$.data.status").value("UNVERIFIED"));
    }
    @Test @WithMockUser(username="11",roles="SYSTEM_ADMIN")
    void systemAdminWhoIsAScopeMemberWithoutBillingPermissionIsForbidden() throws Exception {
        given(service.reconcile(11,EntitlementScopeKind.TEAM,42L,ID))
                .willThrow(new BusinessException(EntitlementErrorCode.SCOPE_FORBIDDEN));
        mvc.perform(post(PATH+"/"+ID+"/reconcile")).andExpect(status().isForbidden());
    }
    @Test @WithMockUser(username="11",roles="ADMIN")
    void contractFromAnotherScopeIsNotFound() throws Exception {
        given(service.detail(11,EntitlementScopeKind.TEAM,42L,ID))
                .willThrow(new BusinessException(EntitlementErrorCode.CONTRACT_NOT_FOUND));
        mvc.perform(get(PATH+"/"+ID)).andExpect(status().isNotFound());
    }
    @Test @WithAnonymousUser
    void anonymousCannotUseTheEndpoint() throws Exception {
        mvc.perform(get(PATH+"/holds")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }
}
