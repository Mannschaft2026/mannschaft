package com.mannschaft.app.billing.api;

import com.mannschaft.app.advertising.operational.MethodSecurityTestConfig;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.billing.api.dto.BillingPriceReconcileHoldResponse;
import com.mannschaft.app.billing.api.dto.BillingPriceReconcileHoldsResponse;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.UUID;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** URL・役割・JSON と十進文字列を HTTP 境界で検証する。 */
@WebMvcTest(BillingPriceReconcileAdminController.class)
@AutoConfigureMockMvc(addFilters = false)
@Import(MethodSecurityTestConfig.class)
class BillingPriceReconcileAdminControllerTest {
    private static final String PATH = "/api/v1/system-admin/billing/price-reconcile";
    private static final UUID ID = UUID.fromString("01999d74-5130-7000-8000-000000002355");
    @Autowired MockMvc mvc;
    @MockitoBean BillingPriceReconcileAdminService service;
    @MockitoBean AuthTokenService tokens;
    @MockitoBean UserLocaleCache locales;
    @MockitoBean ProxyInputConsentRepository consents;
    @MockitoBean ProxyInputContext proxy;

    @Test
    @WithMockUser(roles = "SYSTEM_ADMIN")
    void listsOnlyStoredDataWithTheExactContractFilter() throws Exception {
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
    @WithMockUser(roles = "SYSTEM_ADMIN")
    void postReturnsAnUnverifiedResultWithoutClaimingRecovery() throws Exception {
        given(service.reconcile(ID)).willReturn(BillingPriceReconcileHoldResponse.builder()
                .contractId(ID).status("UNVERIFIED").reason("ITEM_MISMATCH").build());
        mvc.perform(post(PATH + "/" + ID + "/reconcile"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("UNVERIFIED"))
                .andExpect(jsonPath("$.data.reason").value("ITEM_MISMATCH"));
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void tenantAdministratorCannotReadOrReconcile() throws Exception {
        mvc.perform(get(PATH + "/holds")).andExpect(status().isForbidden());
        mvc.perform(post(PATH + "/" + ID + "/reconcile")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    @WithMockUser(roles = "MEMBER")
    void memberCannotReadOrReconcile() throws Exception {
        mvc.perform(get(PATH + "/holds")).andExpect(status().isForbidden());
        mvc.perform(post(PATH + "/" + ID + "/reconcile")).andExpect(status().isForbidden());
        verifyNoInteractions(service);
    }

    @Test
    @WithMockUser(roles = "SYSTEM_ADMIN")
    void malformedContractDoesNotReachTheService() throws Exception {
        mvc.perform(get(PATH + "/holds").param("contractId", "not-a-uuid")).andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }
}
