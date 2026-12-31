package com.mannschaft.app.shiftbudget.service;

import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionDelta;
import com.mannschaft.app.budget.dto.ShiftBudgetCorrectionOverlay;
import com.mannschaft.app.budget.service.ShiftBudgetCorrectionQueryService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.dto.AllocationListResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationResponse;
import com.mannschaft.app.shiftbudget.dto.AllocationUpdateRequest;
import com.mannschaft.app.shiftbudget.dto.ConsumptionSummaryResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * CMP-260909-2152 試練78（Codex r9 P2）: 訂正差額と基準額・消化明細の読取世代を一致させる。
 *
 * <p>割当の基準額（shiftbudget の読取 TX）と訂正差額（budget の読取 TX）の間に、月次締めと訂正が確定する。
 * 予定 1,000 円・確定 0 円の割当を読んだ直後に締めて 1,200 円へ訂正すると、締め前の基準額に締め後の差額を足して
 * 確定額 200 円という「どの時点にも無い値」になる。読む前後の訂正番号を照合する共通の部品で読み直し、締め・訂正後の
 * 整合した値（確定額・消化額とも 1,200 円）を返す。サマリ・割当一覧・詳細・更新応答・閾値判定（試練75）で同じ部品を使う。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CMP-260909-2152 訂正差額と基準額の読取世代の一致（試練78）")
class ShiftBudgetCorrectionConsistentReadTest {

    private static final Long ORG_ID = 10L;
    private static final Long ALLOCATION_ID = 1L;

    @Mock private ShiftBudgetCorrectionQueryService correctionQueryService;
    @Mock private ShiftBudgetAllocationService allocationService;
    @Mock private ShiftBudgetScopeAccessPolicy scopeAccessPolicy;
    @Mock private ShiftBudgetFeatureService featureService;
    @Mock private ShiftBudgetSummaryAccessPolicy summaryPolicy;
    @Mock private ShiftBudgetSummaryService summaryService;

    private ShiftBudgetCorrectionConsistentRead consistentRead;
    private ShiftBudgetAllocationReadFacade readFacade;

    /** 締め前（予定 1,000 円・確定 0 円）。 */
    private final AllocationResponse beforeClose = allocation("1000", "0", "0");
    /** 締め後（1,000 円が確定）。訂正（+200 円）は budget 側。 */
    private final AllocationResponse afterClose = allocation("1000", "1000", "1000");

    @BeforeEach
    void setUp() {
        consistentRead = new ShiftBudgetCorrectionConsistentRead(correctionQueryService);
        readFacade = new ShiftBudgetAllocationReadFacade(allocationService, scopeAccessPolicy, correctionQueryService, consistentRead);
        // 訂正差額は締め・訂正の確定後に読まれる（+200 円）
        given(correctionQueryService.correctionDeltas(any())).willReturn(
                Map.of(ALLOCATION_ID, new ShiftBudgetCorrectionDelta(new BigDecimal("200"), new BigDecimal("200.00"))));
        // 1回目の基準額を読む前は締め記録なし、読んだ後には締めと訂正が確定（訂正番号 1）
        given(correctionQueryService.correctionVersions(List.of(ALLOCATION_ID)))
                .willReturn(Map.of(), Map.of(ALLOCATION_ID, 1L));
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("7", null, List.of()));
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("割当一覧: 基準額を読んだ直後に締めと訂正が確定したら読み直し、締め前の基準額に締め後の差額を足さない")
    void 割当一覧は読取世代を揃える() {
        given(allocationService.listAllocations(ORG_ID, 0, 20)).willReturn(list(beforeClose), list(beforeClose),
                list(afterClose));

        AllocationResponse item = readFacade.list(ORG_ID, 0, 20).items().get(0);

        verify(scopeAccessPolicy).requireBudgetView(7L, ORG_ID);
        assertThat(item.confirmedAmount()).isEqualByComparingTo("1200");
        assertThat(item.consumedAmount()).isEqualByComparingTo("1200");
    }

    @Test
    @DisplayName("割当詳細: 基準額を読んだ直後に締めと訂正が確定したら読み直す")
    void 割当詳細は読取世代を揃える() {
        given(allocationService.getAllocation(ORG_ID, ALLOCATION_ID)).willReturn(beforeClose, afterClose);

        AllocationResponse got = readFacade.get(ORG_ID, ALLOCATION_ID);

        assertThat(got.confirmedAmount()).isEqualByComparingTo("1200");
        assertThat(got.consumedAmount()).isEqualByComparingTo("1200");
    }

    @Test
    @DisplayName("更新応答: 更新の前後で締めと訂正が確定したら、更新は繰り返さずに更新済みの割当を読み直す")
    void 更新応答は更新を繰り返さず読み直す() {
        AllocationUpdateRequest request = mock(AllocationUpdateRequest.class);
        given(allocationService.updateAllocation(ORG_ID, ALLOCATION_ID, request)).willReturn(beforeClose);
        given(allocationService.readAllocationAfterUpdate(ORG_ID, ALLOCATION_ID)).willReturn(afterClose);

        AllocationResponse updated = readFacade.update(ORG_ID, ALLOCATION_ID, request);

        assertThat(updated.confirmedAmount()).isEqualByComparingTo("1200");
        verify(allocationService, times(1)).updateAllocation(ORG_ID, ALLOCATION_ID, request);
    }

    @Test
    @DisplayName("消化サマリ: 訂正情報と消化明細の間に取消と再公開が確定したら、二重計上した応答を返さず読み直す")
    void 消化サマリは読取世代を揃える() {
        ShiftBudgetSummaryFacade facade = new ShiftBudgetSummaryFacade(featureService, summaryPolicy, summaryService,
                correctionQueryService, consistentRead);
        ConsumptionSummaryResponse doubleCounted = mock(ConsumptionSummaryResponse.class);
        ConsumptionSummaryResponse consistent = mock(ConsumptionSummaryResponse.class);
        given(summaryPolicy.requireViewAndDetectAdmin(anyLong(), eq(ORG_ID))).willReturn(true);
        given(correctionQueryService.overlay(ALLOCATION_ID)).willReturn(ShiftBudgetCorrectionOverlay.EMPTY);
        given(summaryService.getConsumptionSummary(eq(ORG_ID), eq(ALLOCATION_ID), anyBoolean(), any()))
                .willReturn(doubleCounted, consistent);

        assertThat(facade.getConsumptionSummary(ORG_ID, ALLOCATION_ID)).isSameAs(consistent);
        verify(correctionQueryService, times(2)).overlay(ALLOCATION_ID);
    }

    @Test
    @DisplayName("訂正が続いて訂正番号が揃わなければ、どの時点にも無い値を返さず 409 BUDGET_026")
    void 揃わなければ409() {
        final long[] revision = {0L};
        given(correctionQueryService.correctionVersions(List.of(ALLOCATION_ID)))
                .willAnswer(inv -> Map.of(ALLOCATION_ID, ++revision[0]));
        given(allocationService.getAllocation(ORG_ID, ALLOCATION_ID)).willReturn(afterClose);

        assertThatThrownBy(() -> readFacade.get(ORG_ID, ALLOCATION_ID))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getErrorCode().getCode()).isEqualTo("BUDGET_026"));
        verify(allocationService, never()).readAllocationAfterUpdate(anyLong(), anyLong());
    }

    private static AllocationListResponse list(AllocationResponse item) {
        return AllocationListResponse.builder().items(List.of(item)).page(0).size(20).total(1L).build();
    }

    private static AllocationResponse allocation(String consumed, String confirmed, String confirmedYen) {
        return AllocationResponse.builder().id(ALLOCATION_ID).organizationId(ORG_ID)
                .allocatedAmount(new BigDecimal("50000")).consumedAmount(new BigDecimal(consumed))
                .confirmedAmount(new BigDecimal(confirmed)).confirmedYenAmount(new BigDecimal(confirmedYen))
                .correctionDeltaTotal(BigDecimal.ZERO).currency("JPY").version(0L).build();
    }
}
