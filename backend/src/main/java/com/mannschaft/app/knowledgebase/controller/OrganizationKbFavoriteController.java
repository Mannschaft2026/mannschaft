package com.mannschaft.app.knowledgebase.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.knowledgebase.dto.KbPageSummaryResponse;
import com.mannschaft.app.knowledgebase.service.KbScopeFacade;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 組織のナレッジベースのお気に入り API。認可と処理は {@link KbScopeFacade} がチームと共通に持つ。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OrganizationKbFavoriteController {

    private static final String SCOPE_TYPE = "ORGANIZATION";

    private final KbScopeFacade kbScopeFacade;

    /** 自分のお気に入りのうち、このスコープの閲覧できるページを取得する。 */
    @GetMapping("/organizations/{orgId}/knowledge-base/favorites")
    public ApiResponse<List<KbPageSummaryResponse>> getOrganizationKbFavorites(@PathVariable Long orgId) {
        return ApiResponse.of(kbScopeFacade.getFavorites(SCOPE_TYPE, orgId));
    }

    /** ページをお気に入りに追加する（閲覧できるページだけ）。 */
    @PostMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/favorite")
    public ApiResponse<Void> addOrganizationKbFavorite(@PathVariable Long orgId, @PathVariable Long pageId) {
        kbScopeFacade.addFavorite(SCOPE_TYPE, orgId, pageId);
        return ApiResponse.of(null);
    }

    /** ページをお気に入りから削除する。 */
    @DeleteMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/favorite")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeOrganizationKbFavorite(@PathVariable Long orgId, @PathVariable Long pageId) {
        kbScopeFacade.removeFavorite(SCOPE_TYPE, orgId, pageId);
    }
}
