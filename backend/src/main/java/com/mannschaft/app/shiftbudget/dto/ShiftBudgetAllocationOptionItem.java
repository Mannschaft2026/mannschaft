package com.mannschaft.app.shiftbudget.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;

/** 割当作成時に選択する最小候補。 */
public record ShiftBudgetAllocationOptionItem(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Long id,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String name,
        LocalDate startDate,
        LocalDate endDate,
        String status,
        Long parentId,
        String categoryType) {
}
