package com.mannschaft.app.promotion.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.promotion.dto.AudienceEstimateResponse;
import com.mannschaft.app.promotion.dto.CreatePromotionRequest;
import com.mannschaft.app.promotion.dto.EstimateAudienceRequest;
import com.mannschaft.app.promotion.dto.PromotionResponse;
import com.mannschaft.app.promotion.dto.PromotionStatsResponse;
import com.mannschaft.app.promotion.dto.SchedulePromotionRequest;
import com.mannschaft.app.promotion.dto.UpdatePromotionRequest;
import com.mannschaft.app.promotion.service.PromotionService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.mannschaft.app.common.SecurityUtils;

/**
 * チームプロモーション管理コントローラー。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@Tag(name = "プロモーション管理（チーム）", description = "F09.2 チームプロモーションCRUD・配信管理")
@RequiredArgsConstructor
public class TeamPromotionController {

    private final PromotionService promotionService;
    /** 親チーム上限の門（CMP-261124-0159 PR-W7）。PromotionService は凍結ストアの照合キーに載るため、門はトランザクションの外のここで通す。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    @GetMapping("/api/v1/teams/{teamId}/promotions")
    @Operation(summary = "プロモーション一覧")
    public ResponseEntity<PagedResponse<PromotionResponse>> list(
            @PathVariable Long teamId,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        requireContentAccess(teamId);
        Page<PromotionResponse> result = promotionService.list("TEAM", teamId, status,
                PageRequest.of(page, Math.min(size, 50)), SecurityUtils.getCurrentUserId());
        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(
                result.getTotalElements(), result.getNumber(), result.getSize(), result.getTotalPages());
        return ResponseEntity.ok(PagedResponse.of(result.getContent(), meta));
    }

    @PostMapping("/api/v1/teams/{teamId}/promotions")
    @Operation(summary = "プロモーション作成")
    public ResponseEntity<ApiResponse<PromotionResponse>> create(
            @PathVariable Long teamId,
            @Valid @RequestBody CreatePromotionRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(
                ApiResponse.of(promotionService.create("TEAM", teamId, SecurityUtils.getCurrentUserId(), request)));
    }

    @GetMapping("/api/v1/teams/{teamId}/promotions/{id}")
    @Operation(summary = "プロモーション詳細")
    public ResponseEntity<ApiResponse<PromotionResponse>> get(
            @PathVariable Long teamId, @PathVariable Long id) {
        requireContentAccess(teamId);
        return ResponseEntity.ok(ApiResponse.of(promotionService.get("TEAM", teamId, id, SecurityUtils.getCurrentUserId())));
    }

    @PutMapping("/api/v1/teams/{teamId}/promotions/{id}")
    @Operation(summary = "プロモーション更新")
    public ResponseEntity<ApiResponse<PromotionResponse>> update(
            @PathVariable Long teamId, @PathVariable Long id,
            @Valid @RequestBody UpdatePromotionRequest request) {
        return ResponseEntity.ok(ApiResponse.of(promotionService.update("TEAM", teamId, id, request, SecurityUtils.getCurrentUserId())));
    }

    @DeleteMapping("/api/v1/teams/{teamId}/promotions/{id}")
    @Operation(summary = "プロモーション削除")
    public ResponseEntity<Void> delete(@PathVariable Long teamId, @PathVariable Long id) {
        promotionService.delete("TEAM", teamId, id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/api/v1/teams/{teamId}/promotions/{id}/publish")
    @Operation(summary = "即時配信")
    public ResponseEntity<ApiResponse<PromotionResponse>> publish(
            @PathVariable Long teamId, @PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(promotionService.publish("TEAM", teamId, id, SecurityUtils.getCurrentUserId())));
    }

    @PostMapping("/api/v1/teams/{teamId}/promotions/{id}/schedule")
    @Operation(summary = "予約配信")
    public ResponseEntity<ApiResponse<PromotionResponse>> schedule(
            @PathVariable Long teamId, @PathVariable Long id,
            @Valid @RequestBody SchedulePromotionRequest request) {
        return ResponseEntity.ok(ApiResponse.of(promotionService.schedule("TEAM", teamId, id, request, SecurityUtils.getCurrentUserId())));
    }

    @PostMapping("/api/v1/teams/{teamId}/promotions/{id}/cancel")
    @Operation(summary = "配信キャンセル")
    public ResponseEntity<ApiResponse<PromotionResponse>> cancel(
            @PathVariable Long teamId, @PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(promotionService.cancel("TEAM", teamId, id, SecurityUtils.getCurrentUserId())));
    }

    @PostMapping("/api/v1/teams/{teamId}/promotions/{id}/approve")
    @Operation(summary = "承認")
    public ResponseEntity<ApiResponse<PromotionResponse>> approve(
            @PathVariable Long teamId, @PathVariable Long id) {
        return ResponseEntity.ok(ApiResponse.of(promotionService.approve("TEAM", teamId, id, SecurityUtils.getCurrentUserId())));
    }

    @GetMapping("/api/v1/teams/{teamId}/promotions/{id}/stats")
    @Operation(summary = "効果測定")
    public ResponseEntity<ApiResponse<PromotionStatsResponse>> getStats(
            @PathVariable Long teamId, @PathVariable Long id) {
        requireContentAccess(teamId);
        return ResponseEntity.ok(ApiResponse.of(promotionService.getStats("TEAM", teamId, id, SecurityUtils.getCurrentUserId())));
    }

    @PostMapping("/api/v1/teams/{teamId}/promotions/estimate-audience")
    @Operation(summary = "配信対象見積")
    public ResponseEntity<ApiResponse<AudienceEstimateResponse>> estimateAudience(
            @PathVariable Long teamId,
            @RequestBody EstimateAudienceRequest request) {
        requireContentAccess(teamId);
        return ResponseEntity.ok(ApiResponse.of(promotionService.estimateAudience("TEAM", teamId, request, SecurityUtils.getCurrentUserId())));
    }

    /**
     * 読み取り（一覧・詳細・統計・配信対象見積）の入口で親チーム上限を判定する（存在確認より先。拒否は部外者と同一の 403 COMMON_002）。
     * 見積は件数（人数）を返す読み取り用の POST のため、同じ門を通す。
     */
    private void requireContentAccess(Long teamId) {
        scopeContentAccessGate.checkScopeContentAccess(SecurityUtils.getCurrentUserId(), teamId, "TEAM");
    }
}
