package com.mannschaft.app.queue.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.queue.QueueScopeType;
import com.mannschaft.app.queue.dto.CategoryResponse;
import com.mannschaft.app.queue.dto.QueueStatusResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.queue.service.QueueAccessGuard;
import com.mannschaft.app.queue.service.QueueContentAccessGate;
import com.mannschaft.app.queue.service.QueueCategoryService;
import com.mannschaft.app.queue.service.QueueStatsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 順番待ちステータスコントローラー。リアルタイムのキュー状況と統計APIを提供する。
 *
 * <p>認可根治戦役 Wave5: read のため membership を {@link QueueAccessGuard} で要求する。
 * 集計対象の categoryId は URL パスの scope 内カテゴリのみから導出されるため、追加の ID 束縛は不要。</p>
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/teams/{teamId}/queue/status")
@Tag(name = "順番待ちステータス", description = "F03.7 順番待ちリアルタイムステータス・統計")
@RequiredArgsConstructor
public class QueueStatusController {

    private final QueueStatsService statsService;
    private final QueueCategoryService categoryService;
    private final QueueAccessGuard accessGuard;
    /** CMP-261124-0159: 中身を返す読み取りの入口（親チーム上限つきの共通の門）。 */
    private final QueueContentAccessGate contentGate;

    /**
     * チーム全体のリアルタイムキューステータスを取得する。
     */
    @GetMapping
    @Operation(summary = "リアルタイムキューステータス")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<QueueStatusResponse>>> getQueueStatus(
            @PathVariable Long teamId) {
        contentGate.requireReadable(SecurityUtils.getCurrentUserId(), teamId);
        List<CategoryResponse> categories = categoryService.listCategories(
                QueueScopeType.TEAM, teamId);
        List<Long> categoryIds = categories.stream()
                .map(CategoryResponse::getId)
                .toList();
        List<QueueStatusResponse> status = statsService.getQueueStatus(categoryIds);
        return ResponseEntity.ok(ApiResponse.of(status));
    }
}
