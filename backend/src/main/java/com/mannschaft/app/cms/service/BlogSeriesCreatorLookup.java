package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.CmsErrorCode;
import com.mannschaft.app.cms.entity.BlogPostSeriesEntity;
import com.mannschaft.app.cms.repository.BlogPostSeriesRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.AccessControlService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * シリーズ更新の前に、更新権限を確認したうえで作成者 ID を引く読み取り専用の窓口。
 *
 * <p>作成者の退会判定の照会は更新の確定前（TX の外）に済ませたい（D-3T）。認可は他ドメイン
 * （role）の読み取りを伴うため、TX を張る {@link BlogSeriesService} には置かず、TX を持たないこの部品に置く
 * （{@code @Transactional} を付けない。付けると D-3T の凍結違反が増える）。権限判定は
 * {@link BlogSeriesService#updateSeries} と同一（スコープ ADMIN/DEPUTY_ADMIN。teamId 優先→organizationId、
 * いずれも null は fail-closed で COMMON_002）。</p>
 */
@Component
@RequiredArgsConstructor
public class BlogSeriesCreatorLookup {

    private final BlogPostSeriesRepository seriesRepository;
    private final AccessControlService accessControlService;

    /**
     * 更新権限を確認し、シリーズの作成者 ID を返す。権限が無ければ作成者を照会せず 403、
     * シリーズが無ければ SERIES_NOT_FOUND。
     */
    public Long findCreatedByForUpdate(Long id, Long userId) {
        BlogPostSeriesEntity entity = seriesRepository.findById(id)
                .orElseThrow(() -> new BusinessException(CmsErrorCode.SERIES_NOT_FOUND));
        if (entity.getTeamId() != null) {
            accessControlService.checkAdminOrAbove(userId, entity.getTeamId(), "TEAM");
        } else if (entity.getOrganizationId() != null) {
            accessControlService.checkAdminOrAbove(userId, entity.getOrganizationId(), "ORGANIZATION");
        } else {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return entity.getCreatedBy();
    }
}
