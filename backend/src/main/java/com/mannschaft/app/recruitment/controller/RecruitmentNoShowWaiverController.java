package com.mannschaft.app.recruitment.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverAnchorResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverCandidateResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverConfirmRequest;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPreviewRequest;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPreviewResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverResponse;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverFacade;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;

@RestController
@RequestMapping("/api/v1/scopes/{scopeType}/{scopeId}")
@Tag(name = "F03.11 募集の欠席処分の免除")
@RequireFeature({"FEATURE_RECRUITMENT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"})
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverController {

    private final RecruitmentNoShowWaiverFacade facade;

    @GetMapping("/no-show-waiver-anchors")
    @Operation(summary = "免除対象を選ぶために自スコープの欠席記録を一覧する")
    public PagedResponse<RecruitmentNoShowWaiverAnchorResponse> findAnchors(
            @PathVariable String scopeType, @PathVariable Long scopeId,
            @RequestParam(defaultValue = "0") int page) {
        return facade.findAnchors(SecurityUtils.getCurrentUserId(), parseScope(scopeType), scopeId, page);
    }

    @GetMapping("/no-shows/{anchorRecordId}/waivers/candidates")
    @Operation(summary = "同じ本人の免除候補を自スコープから取得する")
    public ApiResponse<List<RecruitmentNoShowWaiverCandidateResponse>> findCandidates(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable Long anchorRecordId) {
        return ApiResponse.of(facade.findCandidates(
                SecurityUtils.getCurrentUserId(), parseScope(scopeType), scopeId, anchorRecordId));
    }

    @PostMapping("/no-shows/{anchorRecordId}/waivers/preview")
    @Operation(operationId = "previewRecruitmentNoShowWaiver",
            summary = "選択した欠席を除いた場合の処分結果を試算する")
    public ApiResponse<RecruitmentNoShowWaiverPreviewResponse> preview(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable Long anchorRecordId,
            @RequestBody RecruitmentNoShowWaiverPreviewRequest request) {
        return ApiResponse.of(facade.preview(SecurityUtils.getCurrentUserId(), parseScope(scopeType), scopeId,
                anchorRecordId, request.selectedNoShowIds()));
    }

    @PostMapping("/no-shows/{anchorRecordId}/waivers")
    @Operation(operationId = "confirmRecruitmentNoShowWaiver",
            summary = "欠席を処分集計から免除して関連する処分を再計算する")
    public ApiResponse<RecruitmentNoShowWaiverResponse> confirm(
            @PathVariable String scopeType, @PathVariable Long scopeId, @PathVariable Long anchorRecordId,
            @RequestBody RecruitmentNoShowWaiverConfirmRequest request) {
        return ApiResponse.of(facade.confirm(
                SecurityUtils.getCurrentUserId(), parseScope(scopeType), scopeId, anchorRecordId, request));
    }

    private static RecruitmentScopeType parseScope(String input) {
        return EnumInputParser.parse(RecruitmentScopeType.class, input.toUpperCase(Locale.ROOT), "scopeType");
    }
}
