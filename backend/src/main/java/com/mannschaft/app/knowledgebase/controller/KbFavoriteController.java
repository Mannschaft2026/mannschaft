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
 * チームのナレッジベースのお気に入り API。認可と処理は {@link KbScopeFacade} が組織と共通に持つ。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class KbFavoriteController {

    private static final String SCOPE_TYPE = "TEAM";

    private final KbScopeFacade kbScopeFacade;

    /** 自分のお気に入りのうち、このスコープの閲覧できるページを取得する。 */
    @GetMapping("/teams/{teamId}/knowledge-base/favorites")
    public ApiResponse<List<KbPageSummaryResponse>> getFavorites(@PathVariable Long teamId) {
        return ApiResponse.of(kbScopeFacade.getFavorites(SCOPE_TYPE, teamId));
    }

    /** ページをお気に入りに追加する（閲覧できるページだけ）。 */
    @PostMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/favorite")
    public ApiResponse<Void> addFavorite(@PathVariable Long teamId, @PathVariable Long pageId) {
        kbScopeFacade.addFavorite(SCOPE_TYPE, teamId, pageId);
        return ApiResponse.of(null);
    }

    /** ページをお気に入りから削除する。 */
    @DeleteMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/favorite")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void removeFavorite(@PathVariable Long teamId, @PathVariable Long pageId) {
        kbScopeFacade.removeFavorite(SCOPE_TYPE, teamId, pageId);
    }
}
