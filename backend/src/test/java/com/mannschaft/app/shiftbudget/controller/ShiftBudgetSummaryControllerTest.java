package com.mannschaft.app.shiftbudget.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import com.mannschaft.app.proxy.ProxyInputContext;
import com.mannschaft.app.proxy.repository.ProxyInputConsentRepository;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.dto.AlertResponse;
import com.mannschaft.app.shiftbudget.dto.ConsumptionSummaryResponse;
import com.mannschaft.app.shiftbudget.dto.HourlyRateConsumptionDto;
import com.mannschaft.app.shiftbudget.dto.UserConsumptionDto;
import com.mannschaft.app.shiftbudget.dto.WorkDateConsumptionDto;
import com.mannschaft.app.shiftbudget.service.ShiftBudgetSummaryFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.mannschaft.app.common.security.AccessGuard;

/**
 * {@link ShiftBudgetSummaryController} の MockMvc 結合テスト
 * （Phase 9-δ 第3段で新設、Q7 御裁可）。
 *
 * <p>カバレッジ:</p>
 * <ul>
 *   <li>BUDGET_ADMIN 保有時: {@code by_user} 配列含む全フィールド出力</li>
 *   <li>BUDGET_VIEW のみ: by_user=[] + flags=BY_USER_HIDDEN</li>
 *   <li>SystemAdmin も実組織の BUDGET_VIEW / BUDGET_ADMIN を保有する場合に詳細 View</li>
 *   <li>権限なし → 403</li>
 *   <li>別組織 → 404</li>
 * </ul>
 *
 * <p>フィルターを無効にし、Service・権限判定を mock にした JSON 形状の試験。
 * 実際の所属・権限の強制は {@code ShiftBudgetSummaryRateBreakdownIT} で別に検証する。</p>
 */
@WebMvcTest(ShiftBudgetSummaryController.class)
@AutoConfigureMockMvc(addFilters = false)
@DisplayName("ShiftBudgetSummaryController 結合テスト")
class ShiftBudgetSummaryControllerTest {

    private static final Long USER_ID = 1L;
    private static final Long ORG_ID = 1L;
    private static final Long ALLOCATION_ID = 42L;

    @Autowired
    private MockMvc mockMvc;

    @SuppressWarnings("unused")
    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ShiftBudgetSummaryFacade summaryFacade;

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

    private ConsumptionSummaryResponse responseAsAdmin() {
        return responseAsAdmin(Collections.emptyList());
    }

    private ConsumptionSummaryResponse responseAsAdmin(List<String> flags) {
        return ConsumptionSummaryResponse.builder()
                .allocationId(ALLOCATION_ID)
                .allocatedAmount(new BigDecimal("300000"))
                .consumedAmount(new BigDecimal("245000"))
                .confirmedAmount(new BigDecimal("200000"))
                .plannedAmount(new BigDecimal("45000"))
                .remainingAmount(new BigDecimal("55000"))
                .consumptionRate(new BigDecimal("0.8167"))
                .status("WARN")
                .flags(flags)
                .alerts(List.of(AlertResponse.builder()
                        .id(99L).allocationId(ALLOCATION_ID).thresholdPercent(80)
                        .triggeredAt(LocalDateTime.of(2026, 6, 25, 14, 30))
                        .consumedAmountAtTrigger(new BigDecimal("245000"))
                        .build()))
                .byUser(List.of(
                        UserConsumptionDto.builder().userId(5L)
                                .amount(new BigDecimal("80000"))
                                .hours(new BigDecimal("66.67"))
                                .rateBreakdown(List.of(new HourlyRateConsumptionDto("JPY", new BigDecimal("1200"),
                                        new BigDecimal("66.67"), new BigDecimal("80000"))))
                                .workDateBreakdown(List.of(new WorkDateConsumptionDto(LocalDate.of(2026, 6, 25), "JPY",
                                        new BigDecimal("66.67"), new BigDecimal("80000"))))
                                .build(),
                        UserConsumptionDto.builder().userId(6L)
                                .amount(new BigDecimal("60000"))
                                .hours(new BigDecimal("50.00")).build()))
                .build();
    }

    /** Policy再確認のADMIN結果をFacadeに答えさせる。 */
    private void givenAdmin() {
        given(summaryFacade.requireViewAndDetectAdmin(ORG_ID)).willReturn(true);
    }

    /** BUDGET_VIEW のみで BUDGET_ADMIN は持たない設定。 */
    private void givenViewerOnly() {
        given(summaryFacade.requireViewAndDetectAdmin(ORG_ID)).willReturn(false);
    }

    /** 認可の再確認は集計の後（計算中の失効を拾うため。順序を前に移すと落ちる）。 */
    private void verifyRecheckedAfterAggregation() {
        var order = inOrder(summaryFacade);
        order.verify(summaryFacade).getConsumptionSummary(ORG_ID, ALLOCATION_ID);
        order.verify(summaryFacade).requireViewAndDetectAdmin(ORG_ID);
    }

    @Test
    @DisplayName("BUDGET_ADMIN: 200 + by_user / alerts / 全金額フィールド出力")
    void admin_200() throws Exception {
        givenAdmin();
        given(summaryFacade.getConsumptionSummary(ORG_ID, ALLOCATION_ID)).willReturn(responseAsAdmin());

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}/consumption-summary", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allocation_id").value(ALLOCATION_ID))
                .andExpect(jsonPath("$.data.status").value("WARN"))
                .andExpect(jsonPath("$.data.flags").isArray())
                .andExpect(jsonPath("$.data.flags").isEmpty())
                .andExpect(jsonPath("$.data.allocated_amount").value(300000))
                .andExpect(jsonPath("$.data.consumption_rate").value(0.8167))
                .andExpect(jsonPath("$.data.alerts[0].threshold_percent").value(80))
                .andExpect(jsonPath("$.data.by_user").isArray())
                .andExpect(jsonPath("$.data.by_user[0].user_id").value(5))
                .andExpect(jsonPath("$.data.by_user[0].amount").value(80000))
                .andExpect(jsonPath("$.data.by_user[0].rate_breakdown[0].hourly_rate_snapshot").value(1200))
                .andExpect(jsonPath("$.data.by_user[0].work_date_breakdown[0].work_date").value("2026-06-25"))
                .andExpect(jsonPath("$.data.by_user[0].work_date_breakdown[0].amount").value(80000));
    }

    @Test
    @DisplayName("BUDGET_VIEW のみ: 200 + by_user=[] + BY_USER_HIDDEN")
    void viewerOnly_内訳を隠す() throws Exception {
        givenViewerOnly();
        given(summaryFacade.getConsumptionSummary(ORG_ID, ALLOCATION_ID))
                .willReturn(responseAsAdmin());

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}/consumption-summary", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.allocation_id").value(ALLOCATION_ID))
                .andExpect(jsonPath("$.data.status").value("WARN"))
                .andExpect(jsonPath("$.data.flags.length()").value(1))
                .andExpect(jsonPath("$.data.flags[0]").value("BY_USER_HIDDEN"))
                .andExpect(jsonPath("$.data.allocated_amount").value(300000))
                .andExpect(jsonPath("$.data.by_user").isArray())
                .andExpect(jsonPath("$.data.by_user").isEmpty());
    }

    @Test
    @DisplayName("集計後にADMINが失効したら人別内訳を返さない")
    void viewer_afterAdminAggregation() throws Exception {
        givenViewerOnly();
        ConsumptionSummaryResponse original = responseAsAdmin(List.of("EXISTING_FLAG"));
        given(summaryFacade.getConsumptionSummary(ORG_ID, ALLOCATION_ID)).willReturn(original);

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}/consumption-summary", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.by_user").isArray())
                .andExpect(jsonPath("$.data.by_user").isEmpty())
                .andExpect(jsonPath("$.data.flags[0]").value("EXISTING_FLAG"))
                .andExpect(jsonPath("$.data.flags[1]").value("BY_USER_HIDDEN"))
                .andExpect(jsonPath("$.data.flags.length()").value(2))
                .andExpect(jsonPath("$.data.allocated_amount").value(300000))
                .andExpect(jsonPath("$.data.consumed_amount").value(245000))
                .andExpect(jsonPath("$.data.confirmed_amount").value(200000))
                .andExpect(jsonPath("$.data.planned_amount").value(45000))
                .andExpect(jsonPath("$.data.remaining_amount").value(55000));

        assertThat(original.flags()).containsExactly("EXISTING_FLAG");
        assertThat(original.byUser()).hasSize(2);
        verifyRecheckedAfterAggregation();
    }

    @Test
    @DisplayName("集計後にVIEWが失効したら内訳を拒否する")
    void viewer_afterViewRevoked() throws Exception {
        given(summaryFacade.getConsumptionSummary(ORG_ID, ALLOCATION_ID)).willReturn(responseAsAdmin());
        willThrow(new BusinessException(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED))
                .given(summaryFacade).requireViewAndDetectAdmin(ORG_ID);

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}/consumption-summary", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data.by_user").doesNotHaveJsonPath());
        verifyRecheckedAfterAggregation();
    }

    @Test
    @DisplayName("SystemAdmin + 実組織の VIEW/ADMIN: 200 + by_user 全公開")
    void systemAdmin_byUser公開() throws Exception {
        givenAdmin();
        given(summaryFacade.getConsumptionSummary(ORG_ID, ALLOCATION_ID)).willReturn(responseAsAdmin());

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}/consumption-summary", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.by_user").isArray())
                .andExpect(jsonPath("$.data.by_user[1].user_id").value(6));
    }

    @Test
    @DisplayName("BUDGET_VIEW なし → 403 (Service が BUDGET_VIEW_REQUIRED)")
    void viewなし_403() throws Exception {
        givenViewerOnly();
        willThrow(new BusinessException(ShiftBudgetErrorCode.BUDGET_VIEW_REQUIRED))
                .given(summaryFacade).getConsumptionSummary(eq(ORG_ID), anyLong());

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}/consumption-summary", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("別組織 → 404 (Service が ALLOCATION_NOT_FOUND)")
    void 別組織_404() throws Exception {
        givenViewerOnly();
        willThrow(new BusinessException(ShiftBudgetErrorCode.ALLOCATION_NOT_FOUND))
                .given(summaryFacade).getConsumptionSummary(ORG_ID, ALLOCATION_ID);

        mockMvc.perform(get("/api/v1/shift-budget/allocations/{id}/consumption-summary", ALLOCATION_ID)
                        .header("X-Organization-Id", ORG_ID))
                .andExpect(status().isNotFound());
    }
}
