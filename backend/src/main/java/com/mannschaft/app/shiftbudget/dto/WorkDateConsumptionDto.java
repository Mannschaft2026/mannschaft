package com.mannschaft.app.shiftbudget.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonView;
import com.mannschaft.app.shiftbudget.view.BudgetView;

import java.math.BigDecimal;
import java.time.LocalDate;

/** 一人の消化記録を保存済みの勤務日と通貨で合算した内訳。 */
public record WorkDateConsumptionDto(
        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("work_date")
        LocalDate workDate,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("currency")
        String currency,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("hours")
        BigDecimal hours,

        @JsonView(BudgetView.BudgetViewer.class)
        @JsonProperty("amount")
        BigDecimal amount
) {
}
