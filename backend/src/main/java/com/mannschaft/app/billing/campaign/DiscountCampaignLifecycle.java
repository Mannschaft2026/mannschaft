package com.mannschaft.app.billing.campaign;

import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignCodeEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignCodeRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignLifecycleAuditEntity;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignLifecycleAuditRepository;
import com.mannschaft.app.billing.campaign.persistence.DiscountCampaignRepository;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.time.Clock;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 管理画面や公開 API から未接続の状態遷移基盤。 */
@Service
@RequiredArgsConstructor
public class DiscountCampaignLifecycle {
    private final DiscountCampaignRepository campaigns;
    private final DiscountCampaignCodeRepository codes;
    private final DiscountCampaignLifecycleAuditRepository audit;
    private final SecretTokenVault vault;
    private final Clock clock;
    private final DiscountCampaignPublicationReadiness readiness;

    /** 平文は初回応答だけに含め、文字列表現にも出さない。 */
    public record Publication(UUID revisionId, String maskedCode, String code) {
        @Override public String toString() { return "Publication[revisionId=" + revisionId + ", maskedCode=" + maskedCode + ", code=***]"; }
    }

    @Transactional
    public Publication publish(UUID campaignId, long expectedVersion, long actorId, UUID requestKey) {
        Objects.requireNonNull(campaignId);
        Objects.requireNonNull(requestKey);
        DiscountCampaignEntity campaign = campaigns.findByIdForUpdate(campaignId).orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_005));
        UUID revisionId = Objects.requireNonNull(campaign.getCurrentRevisionId());
        var existing = codes.findByRevisionId(revisionId);
        if (existing.isPresent()) {
            var code = existing.get();
            if (!requestKey.equals(code.getPublishKey()) || actorId != code.getPublishActor()
                    || expectedVersion != code.getPublishVersion()) throw new BusinessException(CommonErrorCode.COMMON_003);
            return new Publication(revisionId, code.getMaskedCode(), null);
        }
        if (!"DRAFT".equals(campaign.getStatus()) || campaign.getVersion() != expectedVersion)
            throw new BusinessException(CommonErrorCode.COMMON_003);
        if (!readiness.canPublish(revisionId))
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "購入準備を確認できません");
        var issued = vault.issueBase64Url();
        String masked = "***" + issued.plaintext().substring(issued.plaintext().length() - 4);
        Instant now = clock.instant();
        codes.save(DiscountCampaignCodeEntity.builder().revisionId(revisionId).codeHash(issued.hash())
                .maskedCode(masked).publishKey(requestKey).publishActor(actorId).publishVersion(expectedVersion)
                .publishedAt(now).build());
        campaign.changeLifecycle("DRAFT", "PUBLISHED", actorId, now);
        audit.save(DiscountCampaignLifecycleAuditEntity.builder().campaignId(campaignId).revisionId(revisionId)
                .operation("PUBLISH").actorId(actorId).requestKey(requestKey).occurredAt(now).build());
        return new Publication(revisionId, masked, issued.plaintext());
    }

    @Transactional
    public void stop(UUID campaignId, long expectedVersion, long actorId, UUID requestKey) {
        Objects.requireNonNull(campaignId);
        Objects.requireNonNull(requestKey);
        DiscountCampaignEntity campaign = campaigns.findByIdForUpdate(campaignId).orElseThrow(() -> new BusinessException(CommonErrorCode.COMMON_005));
        UUID revisionId = Objects.requireNonNull(campaign.getCurrentRevisionId());
        var code = codes.findByRevisionId(revisionId).orElseThrow();
        if (code.getStopKey() != null) {
            if (requestKey.equals(code.getStopKey()) && actorId == code.getStopActor()
                    && expectedVersion == code.getStopVersion()) return;
            throw new BusinessException(CommonErrorCode.COMMON_003);
        }
        if (!"PUBLISHED".equals(campaign.getStatus()) || campaign.getVersion() != expectedVersion)
            throw new BusinessException(CommonErrorCode.COMMON_003);
        Instant now = clock.instant();
        code.stop(requestKey, actorId, expectedVersion, now);
        campaign.changeLifecycle("PUBLISHED", "STOPPED", actorId, now);
        audit.save(DiscountCampaignLifecycleAuditEntity.builder().campaignId(campaignId).revisionId(revisionId)
                .operation("STOP").actorId(actorId).requestKey(requestKey).occurredAt(now).build());
    }
}
