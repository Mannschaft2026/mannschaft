package com.mannschaft.app.shiftbudget.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** 割当作成候補のページ。 */
public record ShiftBudgetAllocationOptionsResponse(
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<ShiftBudgetAllocationOptionItem> items,
        @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long total) { }
