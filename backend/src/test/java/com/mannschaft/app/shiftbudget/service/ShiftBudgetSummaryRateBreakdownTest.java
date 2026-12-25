package com.mannschaft.app.shiftbudget.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.shiftbudget.ShiftBudgetConsumptionStatus;
import com.mannschaft.app.shiftbudget.ShiftBudgetFeatureService;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetAllocationEntity;
import com.mannschaft.app.shiftbudget.entity.ShiftBudgetConsumptionEntity;
import com.mannschaft.app.shiftbudget.repository.BudgetThresholdAlertRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetAllocationRepository;
import com.mannschaft.app.shiftbudget.repository.ShiftBudgetConsumptionRepository;
import com.mannschaft.app.shiftbudget.repository.TodoBudgetLinkRepository;
import com.mannschaft.app.shiftbudget.view.BudgetView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** 集計だけの境界試験。認可・SQL・永続化の証拠は別の実MySQL ITが担う。 */
@ExtendWith(MockitoExtension.class)
class ShiftBudgetSummaryRateBreakdownTest {
    @Mock private ShiftBudgetAllocationRepository allocationRepository;
    @Mock private ShiftBudgetConsumptionRepository consumptionRepository;
    @Mock private TodoBudgetLinkRepository todoBudgetLinkRepository;
    @Mock private BudgetThresholdAlertRepository alertRepository;
    @Mock private ShiftBudgetFeatureService featureService;
    @Mock private AccessControlService accessControlService;
    @InjectMocks private ShiftBudgetSummaryService service;

    @BeforeEach
    void givenAllocation() {
        given(allocationRepository.findByIdAndOrganizationIdAndDeletedAtIsNull(42L, 1L))
                .willReturn(Optional.of(ShiftBudgetAllocationEntity.builder()
                        .allocatedAmount(new BigDecimal("100000")).consumedAmount(new BigDecimal("6200"))
                        .confirmedAmount(BigDecimal.ZERO).build()));
    }

    @Test
    void 同額のscale違いをまとめ時給順に返して従来の合計を保持する() throws Exception {
        given(consumptionRepository.findByAllocationIdAndStatusInAndDeletedAtIsNull(42L,
                List.of(ShiftBudgetConsumptionStatus.PLANNED, ShiftBudgetConsumptionStatus.CONFIRMED)))
                .willReturn(List.of(row("1300", "2"), row("1200.00", "1"), row("1200.0", "2"), row("0", "8")));
        var response = service.getConsumptionSummary(1L, 42L, true);
        JsonNode user = byUser(response).get(0);
        assertThat(user.path("amount").decimalValue()).isEqualByComparingTo("6200");
        assertThat(user.path("hours").decimalValue()).isEqualByComparingTo("13");
        JsonNode rates = user.path("rate_breakdown");
        assertThat(rates.size()).isEqualTo(3);
        assertThat(rates.get(0).path("hourly_rate_snapshot").decimalValue()).isZero();
        assertThat(rates.get(1).path("hourly_rate_snapshot").decimalValue()).isEqualByComparingTo("1200");
        assertThat(rates.get(1).path("hours").decimalValue()).isEqualByComparingTo("3");
        assertThat(rates.get(1).path("amount").decimalValue()).isEqualByComparingTo("3600");
        assertThat(rates.get(2).path("hourly_rate_snapshot").decimalValue()).isEqualByComparingTo("1300");
        verify(consumptionRepository, times(1)).findByAllocationIdAndStatusInAndDeletedAtIsNull(42L,
                List.of(ShiftBudgetConsumptionStatus.PLANNED, ShiftBudgetConsumptionStatus.CONFIRMED));
    }

    @Test
    void 内訳と人の通貨は割当ではなく消化記録の通貨を返す() throws Exception {
        given(consumptionRepository.findByAllocationIdAndStatusInAndDeletedAtIsNull(42L,
                List.of(ShiftBudgetConsumptionStatus.PLANNED, ShiftBudgetConsumptionStatus.CONFIRMED)))
                .willReturn(List.of(row("1200", "1"), row("1200", "2")));
        JsonNode user = byUser(service.getConsumptionSummary(1L, 42L, true)).get(0);
        assertThat(user.path("currency").asText()).isEqualTo("JPY");
        assertThat(user.path("rate_breakdown").get(0).path("currency").asText()).isEqualTo("JPY");
        assertThat(user.path("rate_breakdown").size()).isEqualTo(1);
    }

    @Test
    void 通貨が混在すれば同じ時給でも通貨ごとに分け人の通貨を付けない() throws Exception {
        given(consumptionRepository.findByAllocationIdAndStatusInAndDeletedAtIsNull(42L,
                List.of(ShiftBudgetConsumptionStatus.PLANNED, ShiftBudgetConsumptionStatus.CONFIRMED)))
                .willReturn(List.of(row("10", "2", "USD"), row("10", "1", "JPY")));
        JsonNode user = byUser(service.getConsumptionSummary(1L, 42L, true)).get(0);
        assertThat(user.path("currency").isNull()).isTrue();
        JsonNode rates = user.path("rate_breakdown");
        assertThat(rates.size()).isEqualTo(2);
        assertThat(rates.get(0).path("currency").asText()).isEqualTo("JPY");
        assertThat(rates.get(0).path("hours").decimalValue()).isEqualByComparingTo("1");
        assertThat(rates.get(1).path("currency").asText()).isEqualTo("USD");
        assertThat(rates.get(1).path("amount").decimalValue()).isEqualByComparingTo("20");
    }

    @Test
    void 閲覧者Viewの直列化は人別の勤務日と金額を含み記録時給を含まない() throws Exception {
        LocalDate firstDay = LocalDate.of(2026, 6, 1);
        LocalDate secondDay = firstDay.plusDays(1);
        given(consumptionRepository.findByAllocationIdAndStatusInAndDeletedAtIsNull(42L,
                List.of(ShiftBudgetConsumptionStatus.PLANNED, ShiftBudgetConsumptionStatus.CONFIRMED)))
                .willReturn(List.of(row(6L, "1000", "3", "JPY", secondDay),
                        row(7L, "1000", "3", "JPY", secondDay),
                        row(6L, "1300", "2", "JPY", firstDay),
                        row(6L, "1200", "1", "JPY", firstDay),
                        row(6L, "10", "1", "USD", firstDay)));

        // API は閲覧者の by_user を空にする（AC-D05）。ここは管理者の集計結果に View を掛けたときの項目の制限だけを見る。
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        JsonNode users = mapper.readTree(mapper.writerWithView(BudgetView.BudgetViewer.class)
                .writeValueAsString(service.getConsumptionSummary(1L, 42L, true))).path("by_user");
        assertThat(users.size()).isEqualTo(2);
        assertThat(users.get(0).path("user_id").longValue()).isEqualTo(6L);
        assertThat(users.get(0).path("currency").isNull()).isTrue();
        assertThat(users.get(0).has("rate_breakdown")).isFalse();
        JsonNode days = users.get(0).path("work_date_breakdown");
        assertThat(days.size()).isEqualTo(3);
        assertThat(days.get(0).path("work_date").asText()).isEqualTo("2026-06-01");
        assertThat(days.get(0).path("currency").asText()).isEqualTo("JPY");
        assertThat(days.get(0).path("amount").decimalValue()).isEqualByComparingTo("3800");
        assertThat(days.get(0).path("hours").decimalValue()).isEqualByComparingTo("3");
        assertThat(days.get(0).has("hourly_rate_snapshot")).isFalse();
        assertThat(days.get(1).path("currency").asText()).isEqualTo("USD");
        assertThat(days.get(2).path("work_date").asText()).isEqualTo("2026-06-02");
        assertThat(days.get(2).path("amount").decimalValue()).isEqualByComparingTo("3000");
        assertThat(users.get(1).path("user_id").longValue()).isEqualTo(7L);
        assertThat(users.get(1).path("hours").decimalValue()).isEqualByComparingTo("3");
        assertThat(users.get(1).path("amount").decimalValue()).isEqualByComparingTo("3000");
        assertThat(users.get(1).path("work_date_breakdown").get(0).path("work_date").asText())
                .isEqualTo("2026-06-02");
    }

    private JsonNode byUser(Object response) throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return mapper.readTree(mapper.writerWithView(BudgetView.BudgetAdmin.class)
                .writeValueAsString(response)).path("by_user");
    }

    private ShiftBudgetConsumptionEntity row(String rate, String hours) {
        return row(rate, hours, "JPY");
    }

    private ShiftBudgetConsumptionEntity row(String rate, String hours, String currency) {
        return row(6L, rate, hours, currency, LocalDate.of(2026, 6, 1));
    }

    private ShiftBudgetConsumptionEntity row(Long userId, String rate, String hours, String currency,
                                             LocalDate workDate) {
        BigDecimal r = new BigDecimal(rate);
        BigDecimal h = new BigDecimal(hours);
        return ShiftBudgetConsumptionEntity.builder().userId(userId).workDate(workDate).hourlyRateSnapshot(r)
                .hours(h).amount(r.multiply(h)).currency(currency).build();
    }
}
