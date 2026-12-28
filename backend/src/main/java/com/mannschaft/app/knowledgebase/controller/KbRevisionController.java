package com.mannschaft.app.knowledgebase.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.knowledgebase.dto.KbPageResponse;
import com.mannschaft.app.knowledgebase.dto.KbPageRevisionResponse;
import com.mannschaft.app.knowledgebase.dto.KbPageRevisionSummaryResponse;
import com.mannschaft.app.knowledgebase.service.KbScopeFacade;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * チームのナレッジベースのリビジョン API。認可と処理は {@link KbScopeFacade} が組織と共通に持つ。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class KbRevisionController {

    private static final String SCOPE_TYPE = "TEAM";

    private final KbScopeFacade kbScopeFacade;

    /** リビジョン一覧を取得する（管理者、または見える自分のページの作成者）。 */
    @GetMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/revisions")
    public ApiResponse<List<KbPageRevisionSummaryResponse>> getRevisions(@PathVariable Long teamId,
                                                                         @PathVariable Long pageId) {
        return ApiResponse.of(kbScopeFacade.getRevisions(SCOPE_TYPE, teamId, pageId));
    }

    /** リビジョンの詳細を取得する（閲覧できる人は一覧と同じ）。 */
    @GetMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/revisions/{revisionId}")
    public ApiResponse<KbPageRevisionResponse> getRevision(@PathVariable Long teamId,
                                                           @PathVariable Long pageId,
                                                           @PathVariable Long revisionId) {
        return ApiResponse.of(kbScopeFacade.getRevision(SCOPE_TYPE, teamId, pageId, revisionId));
    }

    /** 指定リビジョンの内容に復元する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PostMapping("/teams/{teamId}/knowledge-base/pages/{pageId}/revisions/{revisionId}/restore")
    public ApiResponse<KbPageResponse> restoreRevision(@PathVariable Long teamId,
                                                       @PathVariable Long pageId,
                                                       @PathVariable Long revisionId) {
        return ApiResponse.of(kbScopeFacade.restoreRevision(SCOPE_TYPE, teamId, pageId, revisionId));
    }
}
