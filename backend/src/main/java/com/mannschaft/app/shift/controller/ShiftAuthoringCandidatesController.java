package com.mannschaft.app.shift.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.shift.dto.ShiftAuthoringCandidatesResponse;
import com.mannschaft.app.shift.service.ShiftAuthoringCandidatesFacade;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import java.time.LocalDate;

/** シフト作成者向けの候補読み取りAPI。実体由来スコープの管理認可はTX外のFacadeで強制する。 */
@RestController
@RequestMapping("/api/v1/shifts")
@RequiredArgsConstructor
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
public class ShiftAuthoringCandidatesController {
    private final ShiftAuthoringCandidatesFacade facade;

    /** 選択日の枠希望・日希望・曜日既定を取得する。 */
    @GetMapping("/schedules/{scheduleId}/authoring-candidates")
    @PreAuthorize("isAuthenticated()")
    @RequireFeature("FEATURE_SHIFT_ENABLED")
    @Operation(summary = "シフト作成用の候補と希望時間帯を取得")
    public ApiResponse<ShiftAuthoringCandidatesResponse> getAuthoringCandidates(
            @PathVariable Long scheduleId,
            @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date) {
        return ApiResponse.of(facade.getAuthoringCandidates(scheduleId, date, SecurityUtils.getCurrentUserId()));
    }
}
