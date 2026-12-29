package com.mannschaft.app.knowledgebase.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.knowledgebase.dto.CreateKbPageRequest;
import com.mannschaft.app.knowledgebase.dto.KbPageResponse;
import com.mannschaft.app.knowledgebase.dto.KbPageSummaryResponse;
import com.mannschaft.app.knowledgebase.dto.MoveKbPageRequest;
import com.mannschaft.app.knowledgebase.dto.UpdateKbPageRequest;
import com.mannschaft.app.knowledgebase.service.KbScopeFacade;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * チームのナレッジベースのページ API。認可と処理は {@link KbScopeFacade} が組織と共通に持つ。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class KbPageController {

    private static final String SCOPE_TYPE = "TEAM";

    private final KbScopeFacade kbScopeFacade;

    /** ページツリーを取得する（閲覧できるページだけ）。 */
    @GetMapping("/teams/{teamId}/knowledge-base/pages")
    public ApiResponse<List<KbPageSummaryResponse>> getPageTree(@PathVariable Long teamId) {
        return ApiResponse.of(kbScopeFacade.getPageTree(SCOPE_TYPE, teamId));
    }

    /** ページ詳細を取得する。 */
    @GetMapping("/teams/{teamId}/knowledge-base/pages/{pageId}")
    public ApiResponse<KbPageResponse> getPage(@PathVariable Long teamId, @PathVariable Long pageId) {
        return ApiResponse.of(kbScopeFacade.getPage(SCOPE_TYPE, teamId, pageId));
    }

    /** ページを作成する（ADMIN / DEPUTY_ADMIN のみ）。slug を省略すると題名から採番する。 */
    @PostMapping("/teams/{teamId}/knowledge-base/pages")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<KbPageResponse> createPage(@PathVariable Long teamId,
                                                  @Valid @RequestBody CreateKbPageRequest request) {
        return ApiResponse.of(kbScopeFacade.createPage(SCOPE_TYPE, teamId, request));
    }

    /** ページを更新する（ADMIN / DEPUTY_ADMIN のみ）。本文・アイコンは省略・null なら変えず、空文字なら空にする。 */
    @PatchMapping("/teams/{teamId}/knowledge-base/pages/{pageId}")
    public ApiResponse<KbPageResponse> updatePage(@PathVariable Long teamId,
                                                  @PathVariable Long pageId,
                                                  @Valid @RequestBody UpdateKbPageRequest request) {
        return ApiResponse.of(kbScopeFacade.updatePage(SCOPE_TYPE, teamId, pageId, request));
    }

    /** ページを子孫ごと論理削除する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @DeleteMapping("/teams/{teamId}/knowledge-base/pages/{pageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deletePage(@PathVariable Long teamId, @PathVariable Long pageId) {
        kbScopeFacade.deletePage(SCOPE_TYPE, teamId, pageId);
    }

    /** ページを移動する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PatchMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/move")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void movePage(@PathVariable Long teamId, @PathVariable Long pageId, @RequestBody MoveKbPageRequest request) {
        kbScopeFacade.movePage(SCOPE_TYPE, teamId, pageId, request.newParentId());
    }

    /** ページを公開する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PatchMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/publish")
    public ApiResponse<KbPageResponse> publishPage(@PathVariable Long teamId, @PathVariable Long pageId) {
        return ApiResponse.of(kbScopeFacade.publishPage(SCOPE_TYPE, teamId, pageId));
    }

    /** ページをアーカイブする（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PatchMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/archive")
    public ApiResponse<KbPageResponse> archivePage(@PathVariable Long teamId, @PathVariable Long pageId) {
        return ApiResponse.of(kbScopeFacade.archivePage(SCOPE_TYPE, teamId, pageId));
    }

    /** 最近更新されたページ一覧を取得する（最大20件、更新日時の降順）。 */
    @GetMapping("/teams/{teamId}/knowledge-base/recent")
    public ApiResponse<List<KbPageSummaryResponse>> getRecentPages(@PathVariable Long teamId) {
        return ApiResponse.of(kbScopeFacade.getRecentPages(SCOPE_TYPE, teamId));
    }

    /** ピン留めページ一覧を取得する。 */
    @GetMapping("/teams/{teamId}/knowledge-base/pins")
    public ApiResponse<List<KbPageSummaryResponse>> getPinnedPages(@PathVariable Long teamId) {
        return ApiResponse.of(kbScopeFacade.getPinnedPages(SCOPE_TYPE, teamId));
    }

    /** ページをピン留めする（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PostMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/pin")
    public ApiResponse<Void> pinPage(@PathVariable Long teamId, @PathVariable Long pageId) {
        kbScopeFacade.pinPage(SCOPE_TYPE, teamId, pageId);
        return ApiResponse.of(null);
    }

    /** ページのピン留めを解除する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @DeleteMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/pin")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unpinPage(@PathVariable Long teamId, @PathVariable Long pageId) {
        kbScopeFacade.unpinPage(SCOPE_TYPE, teamId, pageId);
    }
}
