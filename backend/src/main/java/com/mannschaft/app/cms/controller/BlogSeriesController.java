package com.mannschaft.app.cms.controller;

import com.mannschaft.app.cms.dto.BlogSeriesResponse;
import com.mannschaft.app.cms.dto.CreateSeriesRequest;
import com.mannschaft.app.cms.dto.UpdateSeriesRequest;
import com.mannschaft.app.cms.service.BlogSeriesService;
import com.mannschaft.app.common.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import com.mannschaft.app.common.SecurityUtils;

/**
 * ブログシリーズコントローラー。連載シリーズのCRUD APIを提供する。
 */
@RestController
@RequestMapping("/api/v1/blog/series")
@Tag(name = "ブログシリーズ", description = "F06.1 連載シリーズCRUD")
@RequiredArgsConstructor
public class BlogSeriesController {

    private final BlogSeriesService seriesService;
    private final com.mannschaft.app.cms.service.BlogSeriesCreatorLookup creatorLookup;
    private final com.mannschaft.app.cms.service.BlogWithdrawnUserIdMasker withdrawnUserIdMasker;


    /**
     * シリーズ一覧を取得する。
     */
    @GetMapping
    @Operation(summary = "シリーズ一覧")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "取得成功")
    public ResponseEntity<ApiResponse<List<BlogSeriesResponse>>> listSeries(
            @RequestParam(required = false) Long teamId,
            @RequestParam(required = false) Long organizationId) {
        return ResponseEntity.ok(ApiResponse.of(withdrawnUserIdMasker.maskSeriesList(
                seriesService.listSeries(SecurityUtils.getCurrentUserId(), teamId, organizationId))));
    }

    /**
     * シリーズを作成する。
     */
    @PostMapping
    @Operation(summary = "シリーズ作成")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "201", description = "作成成功")
    public ResponseEntity<ApiResponse<BlogSeriesResponse>> createSeries(
            @Valid @RequestBody CreateSeriesRequest request) {
        BlogSeriesResponse response = seriesService.createSeries(SecurityUtils.getCurrentUserId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * シリーズを更新する。
     */
    @PutMapping("/{id}")
    @Operation(summary = "シリーズ更新")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "200", description = "更新成功")
    public ResponseEntity<ApiResponse<BlogSeriesResponse>> updateSeries(
            @PathVariable Long id,
            @Valid @RequestBody UpdateSeriesRequest request) {
        // 作成者の退会判定の照会は更新の確定前（TX の外）に済ませる。更新の確定後に照会が失敗して
        // 「更新は確定・応答は 500」になるのを避ける（D-3T）。createdBy は更新で変わらない。
        // 更新権限の確認は findCreatedByForUpdate 内で先に行う（権限なしは作成者を照会せず 403）。
        Long userId = SecurityUtils.getCurrentUserId();
        boolean creatorActive = withdrawnUserIdMasker.isActiveCreator(creatorLookup.findCreatedByForUpdate(id, userId));
        BlogSeriesResponse updated = seriesService.updateSeries(id, userId, request);
        return ResponseEntity.ok(ApiResponse.of(withdrawnUserIdMasker.maskSeries(updated, creatorActive)));
    }

    /**
     * シリーズを削除する。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "シリーズ削除")
    @io.swagger.v3.oas.annotations.responses.ApiResponse(responseCode = "204", description = "削除成功")
    public ResponseEntity<Void> deleteSeries(@PathVariable Long id) {
        seriesService.deleteSeries(id, SecurityUtils.getCurrentUserId());
        return ResponseEntity.noContent().build();
    }
}
