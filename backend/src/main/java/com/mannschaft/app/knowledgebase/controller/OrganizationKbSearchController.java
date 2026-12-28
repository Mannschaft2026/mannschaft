package com.mannschaft.app.knowledgebase.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.knowledgebase.dto.KbPageSummaryResponse;
import com.mannschaft.app.knowledgebase.service.KbScopeFacade;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 組織のナレッジベースの検索 API。認可と処理は {@link KbScopeFacade} がチームと共通に持つ。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class OrganizationKbSearchController {

    private static final String SCOPE_TYPE = "ORGANIZATION";

    private final KbScopeFacade kbScopeFacade;

    /** 公開ページを題名・本文で検索する（空白だけの検索語は 400）。 */
    @GetMapping("/organizations/{orgId}/knowledge-base/search")
    public ApiResponse<List<KbPageSummaryResponse>> searchOrganizationKb(@PathVariable Long orgId,
                                                                         @RequestParam String keyword) {
        return ApiResponse.of(kbScopeFacade.search(SCOPE_TYPE, orgId, keyword));
    }
}
