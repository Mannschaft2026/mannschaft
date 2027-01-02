package com.mannschaft.app.recruitment.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.SelfScopedEndpoint;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentPenaltySettingResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentUserPenaltyResponse;
import com.mannschaft.app.recruitment.dto.UpsertPenaltySettingRequest;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import com.mannschaft.app.recruitment.service.RecruitmentPenaltyService;
import com.mannschaft.app.recruitment.service.RecruitmentPenaltySettingService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;

/**
 * F03.11 Phase 5b: ペナルティ設定・管理 Controller (§9.5)。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@Tag(name = "F03.11 募集型予約 / ペナルティ管理", description = "ペナルティ設定・適用・解除")
@RequiredArgsConstructor
public class RecruitmentPenaltyController {

    private final RecruitmentPenaltySettingService settingService;
    private final RecruitmentPenaltyService penaltyService;
    /** 管理者専用の閲覧に親チーム上限を AND する共通の門（CMP-261124-0159 PR-W9。ロールだけが残った元管理者を弾く）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * ペナルティ設定取得。
     */
    @GetMapping("/scopes/{scopeType}/{scopeId}/penalty-settings")
    @Operation(summary = "ペナルティ設定取得 (管理者)")
    public ResponseEntity<ApiResponse<RecruitmentPenaltySettingResponse>> getSetting(
            @PathVariable String scopeType,
            @PathVariable Long scopeId) {
        RecruitmentScopeType scope = parseScopeType(scopeType);
        // 在籍を失いロールだけが残った管理者に、非公開チーム（MEMBERS_AND_ABOVE）の中身を読ませない（拒否は従来と同じ 403 COMMON_002）。
        if (scopeContentAccessGate.isBeyondTeamContentCap(SecurityUtils.getCurrentUserId(), scopeId, scope.name())) {
            throw new com.mannschaft.app.common.BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
        }
        RecruitmentPenaltySettingEntity entity =
                settingService.getSetting(scope, scopeId, SecurityUtils.getCurrentUserId());
        return ResponseEntity.ok(ApiResponse.of(toSettingResponse(entity)));
    }

    /**
     * ペナルティ設定更新（UPSERT）。
     */
    @PutMapping("/scopes/{scopeType}/{scopeId}/penalty-settings")
    @Operation(summary = "ペナルティ設定更新/作成 (管理者, UPSERT)")
    public ResponseEntity<ApiResponse<RecruitmentPenaltySettingResponse>> upsertSetting(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @Valid @RequestBody UpsertPenaltySettingRequest request) {
        RecruitmentScopeType scope = parseScopeType(scopeType);
        RecruitmentPenaltySettingEntity entity = settingService.upsertSetting(
                scope, scopeId, SecurityUtils.getCurrentUserId(),
                request.isEnabled(),
                request.getThresholdCount(),
                request.getThresholdPeriodDays(),
                request.getPenaltyDurationDays(),
                request.getApplyScope(),
                request.isAutoNoShowDetection(),
                request.getDisputeAllowedDays());
        return ResponseEntity.ok(ApiResponse.of(toSettingResponse(entity)));
    }

    /**
     * スコープのペナルティ一覧（管理者用）。
     */
    @GetMapping("/scopes/{scopeType}/{scopeId}/penalties")
    @Operation(summary = "スコープのペナルティ一覧 (管理者)")
    public ResponseEntity<PagedResponse<RecruitmentUserPenaltyResponse>> listPenalties(
            @PathVariable String scopeType,
            @PathVariable Long scopeId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        RecruitmentScopeType scope = parseScopeType(scopeType);
        // 在籍を失いロールだけが残った管理者に、非公開チーム（MEMBERS_AND_ABOVE）の中身を読ませない（拒否は従来と同じ 403 COMMON_002）。
        if (scopeContentAccessGate.isBeyondTeamContentCap(SecurityUtils.getCurrentUserId(), scopeId, scope.name())) {
            throw new com.mannschaft.app.common.BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002);
        }
        List<RecruitmentUserPenaltyEntity> penalties =
                penaltyService.getActivePenalties(scope, scopeId, SecurityUtils.getCurrentUserId());

        // ページング（メモリ内スライス）
        int total = penalties.size();
        int totalPages = (total + size - 1) / size;
        int fromIndex = Math.min(page * size, total);
        int toIndex = Math.min(fromIndex + size, total);
        List<RecruitmentUserPenaltyResponse> content = penalties.subList(fromIndex, toIndex)
                .stream().map(this::toPenaltyResponse).toList();

        PagedResponse.PageMeta meta = new PagedResponse.PageMeta(total, page, size, totalPages);
        return ResponseEntity.ok(PagedResponse.of(content, meta));
    }

    /**
     * 自分のペナルティ確認（本人）。
     */
    @SelfScopedEndpoint("RecruitmentPenaltyService#getMyPenalties が "
            + "SecurityUtils.getCurrentUserId() のみを検索条件に束縛する")
    @GetMapping("/recruitment/penalties/me")
    @Operation(summary = "自分のペナルティ一覧 (本人)")
    public ResponseEntity<ApiResponse<List<RecruitmentUserPenaltyResponse>>> getMyPenalties() {
        List<RecruitmentUserPenaltyEntity> penalties =
                penaltyService.getMyPenalties(SecurityUtils.getCurrentUserId());
        List<RecruitmentUserPenaltyResponse> responses = penalties.stream()
                .map(this::toPenaltyResponse).toList();
        return ResponseEntity.ok(ApiResponse.of(responses));
    }

    /** ペナルティの管理はチーム・組織だけが対象。それ以外の種別は、権限の確認より前に入力エラー（400 COMMON_001）にする。 */
    private RecruitmentScopeType parseScopeType(String scopeType) {
        RecruitmentScopeType scope = EnumInputParser.parse(
                RecruitmentScopeType.class, scopeType.toUpperCase(Locale.ROOT), "scopeType");
        if (scope != RecruitmentScopeType.TEAM && scope != RecruitmentScopeType.ORGANIZATION) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        return scope;
    }

    // ===========================================
    // プライベートマッパー
    // ===========================================

    private RecruitmentPenaltySettingResponse toSettingResponse(RecruitmentPenaltySettingEntity entity) {
        return new RecruitmentPenaltySettingResponse(
                entity.getId(),
                entity.getScopeType() != null ? entity.getScopeType().name() : null,
                entity.getScopeId(),
                entity.isEnabled(),
                entity.getThresholdCount(),
                entity.getThresholdPeriodDays(),
                entity.getPenaltyDurationDays(),
                entity.getApplyScope() != null ? entity.getApplyScope().name() : null,
                entity.isAutoNoShowDetection(),
                entity.getDisputeAllowedDays(),
                entity.getCreatedAt() != null ? entity.getCreatedAt().toString() : null,
                entity.getUpdatedAt() != null ? entity.getUpdatedAt().toString() : null
        );
    }

    private RecruitmentUserPenaltyResponse toPenaltyResponse(RecruitmentUserPenaltyEntity entity) {
        return new RecruitmentUserPenaltyResponse(
                entity.getId(),
                entity.getUserId(),
                entity.getScopeType() != null ? entity.getScopeType().name() : null,
                entity.getScopeId(),
                entity.getPenaltyType(),
                entity.getStartedAt() != null ? entity.getStartedAt().toString() : null,
                entity.getExpiresAt() != null ? entity.getExpiresAt().toString() : null,
                entity.getLiftedAt() != null ? entity.getLiftedAt().toString() : null,
                entity.getLiftReason() != null ? entity.getLiftReason().name() : null,
                entity.isActive(),
                entity.getCreatedAt() != null ? entity.getCreatedAt().toString() : null
        );
    }
}
