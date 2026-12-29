package com.mannschaft.app.knowledgebase.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.knowledgebase.KnowledgeBaseMapper;
import com.mannschaft.app.knowledgebase.dto.KbPageSummaryResponse;
import com.mannschaft.app.knowledgebase.dto.KbUploadUrlRequest;
import com.mannschaft.app.knowledgebase.dto.KbUploadUrlResponse;
import com.mannschaft.app.knowledgebase.service.KbAccessGuard;
import com.mannschaft.app.knowledgebase.service.KbImageService;
import com.mannschaft.app.knowledgebase.service.KbScopeFacade;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * ナレッジベース検索・画像アップロードコントローラー。
 * 全文検索APIおよび画像アップロードURL取得APIを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class KbSearchController {

    private static final String SCOPE_TYPE = "TEAM";

    private final KbScopeFacade kbScopeFacade;
    private final KbImageService kbImageService;
    private final KnowledgeBaseMapper mapper;
    private final KbAccessGuard kbAccessGuard;

    /** 公開ページを題名・本文で検索する（空白だけの検索語は 400）。 */
    @GetMapping("/teams/{teamId}/knowledge-base/search")
    public ApiResponse<List<KbPageSummaryResponse>> search(@PathVariable Long teamId, @RequestParam String keyword) {
        return ApiResponse.of(kbScopeFacade.search(SCOPE_TYPE, teamId, keyword));
    }

    /**
     * 画像アップロード用 Pre-signed URL を取得する。
     *
     * @param teamId  チームID
     * @param request アップロードURLリクエスト
     * @return アップロードURLレスポンス
     */
    @PostMapping("/teams/{teamId}/knowledge-base/upload-url")
    public ApiResponse<KbUploadUrlResponse> getUploadUrl(@PathVariable Long teamId,
                                                          @Valid @RequestBody KbUploadUrlRequest request) {
        Long userId = SecurityUtils.getCurrentUserId();
        kbAccessGuard.requireAdmin(userId, teamId, SCOPE_TYPE);

        KbImageService.ImageUploadUrlResult result = kbImageService
                .generateUploadUrl(SCOPE_TYPE, teamId, userId, request.contentType(), request.fileSize())
                .getData();

        return ApiResponse.of(mapper.toUploadUrlResponse(result));
    }
}
