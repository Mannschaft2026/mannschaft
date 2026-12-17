package com.mannschaft.app.recruitment.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverScopeAuditDetailResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverSystemAuditDetailResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverTargetDetailResponse;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverDetailFacade;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

/** 欠席免除の確定済み結果と監査証跡を、認可された閲覧者に返す。 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@Tag(name = "募集欠席免除")
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverDetailController {

    private final RecruitmentNoShowWaiverDetailFacade detailFacade;

    @Operation(summary = "本人の欠席免除詳細")
    @SelfScopedEndpoint("認証主体のIDと操作UUIDの複合条件で、現役本人の確定操作だけを参照する")
    @AlwaysReachable(category = AlwaysReachableCategory.PUBLIC_LIFELINE,
            reason = "募集機能の停止中も、確定済みの本人通知から自身の免除結果を確認できるようにするため")
    @GetMapping("/notifications/recruitment-waivers/{operationId}")
    public ResponseEntity<ApiResponse<RecruitmentNoShowWaiverTargetDetailResponse>> getTargetDetail(
            @PathVariable UUID operationId) {
        return noStore(detailFacade.forTarget(operationId, SecurityUtils.getCurrentUserId()));
    }

    @Operation(summary = "自スコープの欠席免除監査詳細")
    @AuthorizedInService
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "自スコープの監査証跡を募集機能のGate状態にかかわらず確認可能にするため")
    @GetMapping("/scopes/{scopeType}/{scopeId}/audit-logs/recruitment-waivers/{operationId}")
    public ResponseEntity<ApiResponse<RecruitmentNoShowWaiverScopeAuditDetailResponse>> getScopeDetail(
            @PathVariable RecruitmentScopeType scopeType, @PathVariable Long scopeId,
            @PathVariable UUID operationId) {
        return noStore(detailFacade.forScope(operationId, scopeType, scopeId, SecurityUtils.getCurrentUserId()));
    }

    @Operation(summary = "運営向け欠席免除監査詳細")
    @AuthorizedInService
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "運営の監査証跡を募集機能のGate状態にかかわらず確認可能にするため")
    @GetMapping("/admin/audit-logs/recruitment-waivers/{operationId}")
    public ResponseEntity<ApiResponse<RecruitmentNoShowWaiverSystemAuditDetailResponse>> getSystemDetail(
            @PathVariable UUID operationId) {
        return noStore(detailFacade.forSystem(operationId, SecurityUtils.getCurrentUserId()));
    }

    private static <T> ResponseEntity<ApiResponse<T>> noStore(T detail) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(ApiResponse.of(detail));
    }
}
