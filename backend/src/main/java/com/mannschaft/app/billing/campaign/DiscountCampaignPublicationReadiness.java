package com.mannschaft.app.billing.campaign;

import java.util.UUID;
import org.springframework.stereotype.Component;

/** 課金経路との接続が成立するまでは公開を閉じる。 */
@Component
class DiscountCampaignPublicationReadiness {
    boolean canPublish(UUID revisionId) {
        return false;
    }
}
