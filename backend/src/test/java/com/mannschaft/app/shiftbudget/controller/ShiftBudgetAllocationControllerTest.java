package com.mannschaft.app.shiftbudget.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.dto.AllocationCreateRequest;
import com.mannschaft.app.shiftbudget.dto.AllocationListResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationUpdateRequest;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAllocationReadFacade;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAllocationService;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetAllocationOptionsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.mannschaft.app.common.security.AccessGuard;

/**
 * {@link ShiftBudgetAllocationController} の MockMvc 結合テスト（Phase 9-β / API #1〜#4）。
 *
 * <p>カバレッジ:</p>
 * <ul>
 *   <li>各エンドポイントの HTTP ステータス + JSON 形状</li>
 *   <li>ALLOCATION_NOT_FOUND → 404, ALLOCATION_ALREADY_EXISTS → 409, OPTIMISTIC_LOCK → 409</li>
 *   <li>BUDGET_VIEW/MANAGE → 403</li>
 * </ul>
 *
 * <p>Phase 9-δ 第3段で {@code consumption-summary} は
 * {@link ShiftBudgetSummaryController} に切り出し済（Q7 御裁可）。
 * 該当テストは {@code ShiftBudgetSummaryControllerTest} 参照。</p>
 */
@WebMvcTest(ShiftBudgetAllocationController.class)
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("ShiftBudgetAllocationController 結合テスト")
class ShiftBudgetAllocationControllerTest {

    private static final Long USER_ID = 1L;
    private static final Long ORG_ID = 1L;
    private static final Long ALLOCATION_ID = 42L;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ShiftBudgetAllocationService allocationService;

    /** CMP-260909-2152: 一覧・詳細・更新・削除は段取り役（訂正の重ね合わせ・旧締めの補完）経由。 */
    @MockitoBean
    private ShiftBudgetAllocationReadFacade readFacade;

    @MockitoBean
    private ShiftBudgetAllocationOptionsService optionsService;

    @MockitoBean
    private com.mannschaft.app.shiftbudget.service.ShiftBudgetConfirmedConsumptionService confirmedConsumptionService;

    @MockitoBean
    private AuthTokenService authTokenService;

    @MockitoBean
    private UserLocaleCache userLocaleCache;

    @MockitoBean
    private ProxyInputConsentRepository proxyInputConsentRepository;

    @MockitoBean
    private ProxyInputContext proxyInputContext;

    /** @WebMvcTest コンテキスト用: @EnableMethodSecurity 有効化後の SpEL ガード依存解決 */
    @MockitoBean
    private AccessGuard accessGuard;

    @BeforeEach
    void setUpSecurityContext() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of()));
    }

    private AllocationResponse sampleResponse() {
        return AllocationResponse.builder()
                .id(ALLOCATION_ID).organizationId(ORG_ID).teamId(12L)
                .fiscalYearId(3L).budgetCategoryId(17L)
                .periodStart(LocalDate.of(2026, 6, 1))
                .periodEnd(LocalDate.of(2026, 6, 30))
                .allocatedAmount(new BigDecimal("300000"))
                .consumedAmount(BigDecimal.ZERO)
                .confirmedAmount(BigDecimal.ZERO)
                .currency("JPY").createdBy(USER_ID).version(0L)
                .createdAt(LocalDateTime.of(2026, 5, 3, 10, 0))
                .build();
    }

    @org.junit.jupiter.api.Test
    @DisplayName("GET /allocations: 一覧 → 200 + items")
    void list_200() throws Exception {
        given(readFacade.list(eq(ORG_ID), eq(0), eq(20)))
                .willReturn(AllocationListResponse.builder()
                        .items(List.of(sampleResponse()))
                        .page(0).size(20).total(1L).build());

        mockMvc.perform(get("/api/v1/shift-budget/allocations")
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items").isArray())
                .andExpect(jsonPath("$.data.items[0].id").value(ALLOCATION_ID))
                .andExpect(jsonPath("$.data.items[0].allocated_amount").value(300000));
    }

    @org.junit.jupiter.api.Test
    @DisplayName("POST /allocations: 作成 → 201")
    void create_201() throws Exception {
        AllocationCreateRequest req = new AllocationCreateRequest(
                12L, null, 3L, 17L,
                LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30),
                new BigDecimal("300000"), "JPY", "test");
        given(allocationService.createAllocation(eq(ORG_ID), any())).willReturn(sampleResponse());

        mockMvc.perform(post("/api/v1/shift-budget/allocations")
                        .header("X-Organization-Id", ORG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.id").value(ALLOCATION_ID));
    }

    @org.junit.jupiter.api.Test
    @DisplayName("POST /allocations: 重複 → 409")
    void create_重複_409() throws Exception {
        AllocationCreateRequest req = new AllocationCreateRequest(
                12L, null, 3L, 17L,
                LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30),
                new BigDecimal("300000"), null, null);
        willThrow(new BusinessException(ShiftBudgetErrorCode.ALLOCATION_ALREADY_EXISTS))
                .given(allocationService).createAllocation(eq(ORG_ID), any());

        mockMvc.perform(post("/api/v1/shift-budget/allocations")
                        .header("X-Organization-Id", ORG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isConflict());
    }

    @org.junit.jupiter.api.Test
    @DisplayName("GET /allocations/{id}: 詳細 → 200")
    void get_200() throws Exception {
        given(readFacade.get(ORG_ID, ALLOCATION_ID)).willReturn(sampleResponse());

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(ALLOCATION_ID));
    }

    @org.junit.jupiter.api.Test
    @DisplayName("GET /allocations/{id}: 別組織 → 404")
    void get_別組織_404() throws Exception {
        willThrow(new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND))
                .given(readFacade).get(ORG_ID, ALLOCATION_ID);

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isNotFound());
    }

    @org.junit.jupiter.api.Test
    @DisplayName("PUT /allocations/{id}: 楽観ロック → 409")
    void put_楽観ロック_409() throws Exception {
        AllocationUpdateRequest req = new AllocationUpdateRequest(
                new BigDecimal("400000"), "増額", 99L);
        willThrow(new BusinessException(ShiftBudgetErrorCode.OPTIMISTIC_LOCK_CONFLICT))
                .given(readFacade).update(eq(ORG_ID), eq(ALLOCATION_ID), any());

        mockMvc.perform(put("/api/v1/shift-budget/allocations/{id}", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(req)))
                .andExpect(status().isConflict());
    }

    @org.junit.jupiter.api.Test
    @DisplayName("DELETE /allocations/{id}: 正常 → 204")
    void delete_204() throws Exception {
        mockMvc.perform(delete("/api/v1/shift-budget/allocations/{id}", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isNoContent());
    }

    @org.junit.jupiter.api.Test
    @DisplayName("DELETE /allocations/{id}: PLANNED 残存 → 409")
    void delete_planned残存_409() throws Exception {
        willThrow(new BusinessException(ShiftBudgetErrorCode.HAS_CONSUMPTIONS_PLANNED))
                .given(readFacade).delete(ORG_ID, ALLOCATION_ID);

        mockMvc.perform(delete("/api/v1/shift-budget/allocations/{id}", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isConflict());
    }

    @org.junit.jupiter.api.Test
    @DisplayName("CMP-260910-1558 POST /allocations/{id}/confirmed-consumptions/release: 正常 → 200")
    void release_200() throws Exception {
        given(confirmedConsumptionService.release(ORG_ID, ALLOCATION_ID, "後始末"))
                .willReturn(new com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionReleaseResponse(
                        ALLOCATION_ID, 2, new java.math.BigDecimal("9600")));

        mockMvc.perform(post("/api/v1/shift-budget/allocations/{id}/confirmed-consumptions/release", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"後始末\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.released_count").value(2));
    }

    @org.junit.jupiter.api.Test
    @DisplayName("CMP-260910-1558 POST release: 理由が空 → 400（サービスを呼ばない）")
    void release_理由空_400() throws Exception {
        mockMvc.perform(post("/api/v1/shift-budget/allocations/{id}/confirmed-consumptions/release", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\" \"}"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(confirmedConsumptionService);
    }

    @org.junit.jupiter.api.Test
    @DisplayName("CMP-260910-1558 POST release: 会計計上済み → 409")
    void release_計上済み_409() throws Exception {
        willThrow(new BusinessException(ShiftBudgetErrorCode.CONFIRMED_CONSUMPTIONS_POSTED))
                .given(confirmedConsumptionService).release(ORG_ID, ALLOCATION_ID, "後始末");

        mockMvc.perform(post("/api/v1/shift-budget/allocations/{id}/confirmed-consumptions/release", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"後始末\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error.code").value("SHIFT_BUDGET_034"));
    }
}
