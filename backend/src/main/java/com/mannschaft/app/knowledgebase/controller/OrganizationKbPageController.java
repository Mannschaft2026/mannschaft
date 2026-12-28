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
 * 組織のナレッジベースのページ API。認可と処理は {@link KbScopeFacade} がチームと共通に持つ。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OrganizationKbPageController {

    private static final String SCOPE_TYPE = "ORGANIZATION";

    private final KbScopeFacade kbScopeFacade;

    /** ページツリーを取得する（閲覧できるページだけ）。 */
    @GetMapping("/organizations/{orgId}/knowledge-base/pages")
    public ApiResponse<List<KbPageSummaryResponse>> getOrganizationKbPageTree(@PathVariable Long orgId) {
        return ApiResponse.of(kbScopeFacade.getPageTree(SCOPE_TYPE, orgId));
    }

    /** ページ詳細を取得する。 */
    @GetMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}")
    public ApiResponse<KbPageResponse> getOrganizationKbPage(@PathVariable Long orgId, @PathVariable Long pageId) {
        return ApiResponse.of(kbScopeFacade.getPage(SCOPE_TYPE, orgId, pageId));
    }

    /** ページを作成する（ADMIN / DEPUTY_ADMIN のみ）。slug を省略すると題名から採番する。 */
    @PostMapping("/organizations/{orgId}/knowledge-base/pages")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiResponse<KbPageResponse> createOrganizationKbPage(@PathVariable Long orgId,
                                                                @Valid @RequestBody CreateKbPageRequest request) {
        return ApiResponse.of(kbScopeFacade.createPage(SCOPE_TYPE, orgId, request));
    }

    /** ページを更新する（ADMIN / DEPUTY_ADMIN のみ）。本文・アイコンは省略・null なら変えず、空文字なら空にする。 */
    @PatchMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}")
    public ApiResponse<KbPageResponse> updateOrganizationKbPage(@PathVariable Long orgId,
                                                                @PathVariable Long pageId,
                                                                @Valid @RequestBody UpdateKbPageRequest request) {
        return ApiResponse.of(kbScopeFacade.updatePage(SCOPE_TYPE, orgId, pageId, request));
    }

    /** ページを子孫ごと論理削除する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @DeleteMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteOrganizationKbPage(@PathVariable Long orgId, @PathVariable Long pageId) {
        kbScopeFacade.deletePage(SCOPE_TYPE, orgId, pageId);
    }

    /** ページを移動する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PatchMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/move")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void moveOrganizationKbPage(@PathVariable Long orgId,
                                       @PathVariable Long pageId,
                                       @RequestBody MoveKbPageRequest request) {
        kbScopeFacade.movePage(SCOPE_TYPE, orgId, pageId, request.newParentId());
    }

    /** ページを公開する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PatchMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/publish")
    public ApiResponse<KbPageResponse> publishOrganizationKbPage(@PathVariable Long orgId, @PathVariable Long pageId) {
        return ApiResponse.of(kbScopeFacade.publishPage(SCOPE_TYPE, orgId, pageId));
    }

    /** ページをアーカイブする（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PatchMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/archive")
    public ApiResponse<KbPageResponse> archiveOrganizationKbPage(@PathVariable Long orgId, @PathVariable Long pageId) {
        return ApiResponse.of(kbScopeFacade.archivePage(SCOPE_TYPE, orgId, pageId));
    }

    /** 最近更新されたページ一覧を取得する（最大20件、更新日時の降順）。 */
    @GetMapping("/organizations/{orgId}/knowledge-base/recent")
    public ApiResponse<List<KbPageSummaryResponse>> getOrganizationKbRecentPages(@PathVariable Long orgId) {
        return ApiResponse.of(kbScopeFacade.getRecentPages(SCOPE_TYPE, orgId));
    }

    /** ピン留めページ一覧を取得する。 */
    @GetMapping("/organizations/{orgId}/knowledge-base/pins")
    public ApiResponse<List<KbPageSummaryResponse>> getOrganizationKbPinnedPages(@PathVariable Long orgId) {
        return ApiResponse.of(kbScopeFacade.getPinnedPages(SCOPE_TYPE, orgId));
    }

    /** ページをピン留めする（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PostMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/pin")
    public ApiResponse<Void> pinOrganizationKbPage(@PathVariable Long orgId, @PathVariable Long pageId) {
        kbScopeFacade.pinPage(SCOPE_TYPE, orgId, pageId);
        return ApiResponse.of(null);
    }

    /** ページのピン留めを解除する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @DeleteMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/pin")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void unpinOrganizationKbPage(@PathVariable Long orgId, @PathVariable Long pageId) {
        kbScopeFacade.unpinPage(SCOPE_TYPE, orgId, pageId);
    }
}
