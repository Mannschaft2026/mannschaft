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
 * 組織のナレッジベースのリビジョン API。認可と処理は {@link KbScopeFacade} がチームと共通に持つ。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OrganizationKbRevisionController {

    private static final String SCOPE_TYPE = "ORGANIZATION";

    private final KbScopeFacade kbScopeFacade;

    /** リビジョン一覧を取得する（管理者、または見える自分のページの作成者）。 */
    @GetMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/revisions")
    public ApiResponse<List<KbPageRevisionSummaryResponse>> getOrganizationKbRevisions(@PathVariable Long orgId,
                                                                                       @PathVariable Long pageId) {
        return ApiResponse.of(kbScopeFacade.getRevisions(SCOPE_TYPE, orgId, pageId));
    }

    /** リビジョンの詳細を取得する（閲覧できる人は一覧と同じ）。 */
    @GetMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/revisions/{revisionId}")
    public ApiResponse<KbPageRevisionResponse> getOrganizationKbRevision(@PathVariable Long orgId,
                                                                         @PathVariable Long pageId,
                                                                         @PathVariable Long revisionId) {
        return ApiResponse.of(kbScopeFacade.getRevision(SCOPE_TYPE, orgId, pageId, revisionId));
    }

    /** 指定リビジョンの内容に復元する（ADMIN / DEPUTY_ADMIN のみ）。 */
    @PostMapping("/organizations/{orgId}/knowledge-base/pages/{pageId}/revisions/{revisionId}/restore")
    public ApiResponse<KbPageResponse> restoreOrganizationKbRevision(@PathVariable Long orgId,
                                                                     @PathVariable Long pageId,
                                                                     @PathVariable Long revisionId) {
        return ApiResponse.of(kbScopeFacade.restoreRevision(SCOPE_TYPE, orgId, pageId, revisionId));
    }
}
