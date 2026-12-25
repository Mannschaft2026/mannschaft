package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.ShiftBudgetErrorCode;
import com.mannschaft.app.shiftbudget.dto.ConfirmedConsumptionReleaseResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * CMP-260910-1558: 確定済み消化の一覧・解除の入口（権限判定 → 帳簿 → 監査ログの順序）を固定する。
 * 実 DB を通す契約は {@code ShiftBudgetConfirmedConsumptionReleaseIT} が担う。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CMP-260910-1558 ShiftBudgetConfirmedConsumptionService")
class ShiftBudgetConfirmedConsumptionServiceTest {

    private static final Long ORG_ID = 10L;
    private static final Long ALLOCATION_ID = 20L;
    private static final Long USER_ID = 30L;

    @Mock private ShiftBudgetAllocationService allocationService;
    @Mock private ShiftBudgetConfirmedConsumptionLedger ledger;
    @Mock private AuditLogService auditLogService;

    private ShiftBudgetConfirmedConsumptionService service;

    @BeforeEach
    void setUp() {
        service = new ShiftBudgetConfirmedConsumptionService(allocationService, ledger, auditLogService,
                new ObjectMapper());
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(USER_ID.toString(), null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("権限が無ければ帳簿にも監査ログにも触れない")
    void 権限なしは帳簿に触れない() {
        willThrow(new BusinessException(ShiftBudgetErrorCode.BUDGET_ADMIN_REQUIRED))
                .given(allocationService).requireAllocationCreationAccess(ORG_ID);

        assertThatThrownBy(() -> service.release(ORG_ID, ALLOCATION_ID, "理由"))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.list(ORG_ID, ALLOCATION_ID))
                .isInstanceOf(BusinessException.class);

        verifyNoInteractions(ledger, auditLogService);
    }

    @Test
    @DisplayName("解除が成功したら、理由・件数・消化 ID だけを監査ログへ記録し（解除額は残さない）、結果を返す")
    void 解除成功で監査ログを記録する() throws Exception {
        given(ledger.release(ORG_ID, ALLOCATION_ID)).willReturn(new ShiftBudgetConfirmedConsumptionLedger.ReleaseResult(
                ALLOCATION_ID, 7L, List.of(101L, 102L), new BigDecimal("9600")));

        ConfirmedConsumptionReleaseResponse response = service.release(ORG_ID, ALLOCATION_ID, "  後始末  ");

        assertThat(response.releasedCount()).isEqualTo(2);
        assertThat(response.releasedAmount()).isEqualByComparingTo("9600");
        ArgumentCaptor<String> metadata = ArgumentCaptor.forClass(String.class);
        verify(auditLogService).recordSync(eq(ShiftBudgetConfirmedConsumptionService.AUDIT_EVENT_RELEASED),
                eq(USER_ID), eq(null), eq(7L), eq(ORG_ID), eq(null), eq(null), eq(null), metadata.capture());
        JsonNode json = new ObjectMapper().readTree(metadata.getValue());
        assertThat(json.fieldNames()).toIterable()
                .containsExactlyInAnyOrder("allocation_id", "released_count", "consumption_ids", "reason");
        assertThat(json.path("allocation_id").isIntegralNumber()).as("allocation_id は数値").isTrue();
        assertThat(json.path("released_count").isIntegralNumber()).as("released_count は数値").isTrue();
        assertThat(json.path("allocation_id").asLong()).isEqualTo(20L);
        assertThat(json.path("released_count").asInt()).isEqualTo(2);
        assertThat(json.path("consumption_ids").toString()).isEqualTo("[101,102]");
        assertThat(json.path("reason").asText()).isEqualTo("後始末");
        assertThat(metadata.getValue()).as("解除額は値としても残さない").doesNotContain("9600");
    }

    @Test
    @DisplayName("解除が拒否されたら監査ログを記録しない")
    void 解除拒否では監査ログを記録しない() {
        willThrow(new BusinessException(ShiftBudgetErrorCode.CONFIRMED_CONSUMPTIONS_POSTED))
                .given(ledger).release(ORG_ID, ALLOCATION_ID);

        assertThatThrownBy(() -> service.release(ORG_ID, ALLOCATION_ID, "理由"))
                .isInstanceOf(BusinessException.class);

        verify(auditLogService, never()).recordSync(anyString(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(auditLogService, never()).record(anyString(), any(), any(), any(), any(), any(), any(), any(), any());
    }
}
