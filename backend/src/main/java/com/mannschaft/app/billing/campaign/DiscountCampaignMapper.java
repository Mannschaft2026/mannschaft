package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignProductEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRevisionEntity;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;

import java.util.List;

/** 運営向けのキャンペーン条件を永続化形式から組み立てる。 */
@Mapper(componentModel = "spring")
public interface DiscountCampaignMapper {
    @Mapping(target = "id", source = "campaign.id")
    @Mapping(target = "revision", source = "revision.revisionNumber")
    DiscountCampaignResponse toResponse(DiscountCampaignEntity campaign, DiscountCampaignRevisionEntity revision,
                                        List<DiscountCampaignProduct> products, List<EntitlementScopeKind> scopeKinds);

    DiscountCampaignProduct toProduct(DiscountCampaignProductEntity product);
}
