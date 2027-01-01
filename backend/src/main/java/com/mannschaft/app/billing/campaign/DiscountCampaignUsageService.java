package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRepository;
import com.mannschaft.app.billing.campaign.purchase.CampaignPurchaseRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.CursorPagedResponse;
import com.mannschaft.app.common.paging.PageRequests;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 管理対象の購入記録をカーソルで取得する。 */
@Service
@RequiredArgsConstructor
public class DiscountCampaignUsageService {
    private static final int MAX_PAGE_SIZE = 100;
    private final DiscountCampaignRepository campaigns;
    private final CampaignPurchaseRepository purchases;

    @Transactional(readOnly = true)
    public CursorPagedResponse<DiscountCampaignUsage> list(UUID campaignId, String cursor, int limit) {
        if (limit < 1 || limit > MAX_PAGE_SIZE) throw new BusinessException(CommonErrorCode.COMMON_001);
        if (!campaigns.existsById(campaignId)) throw new BusinessException(CommonErrorCode.COMMON_005);
        UUID after = null;
        if (cursor != null) {
            try { after = UUID.fromString(cursor); }
            catch (IllegalArgumentException ex) { throw new BusinessException(CommonErrorCode.COMMON_001); }
            if (!after.toString().equals(cursor)) throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        var page = PageRequests.of(0, limit + 1, MAX_PAGE_SIZE + 1);
        var rows = after == null ? purchases.findByCampaignIdOrderByIdAsc(campaignId, page)
                : purchases.findByCampaignIdAndIdGreaterThanOrderByIdAsc(campaignId, after, page);
        boolean hasNext = rows.size() > limit;
        var selected = rows.stream().limit(limit).toList();
        var data = selected.stream().map(p -> new DiscountCampaignUsage(p.getId(), p.getRevisionId(), p.getScopeKind(),
                p.getScopeId(), p.getProductKind(), p.getProductKey(), p.getStatus(), p.getCurrency(),
                p.getExpectedAmount(), p.getCreatedAt())).toList();
        return CursorPagedResponse.of(data, new CursorPagedResponse.CursorMeta(
                hasNext ? selected.getLast().getId().toString() : null, hasNext, limit));
    }
}
