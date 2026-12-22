package com.mannschaft.app.billing.campaign.persistence;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import java.time.Instant;
import java.util.UUID;

/** 施策コードの照合値と操作の冪等記録。原文は保持しない。 */
@Entity
@Table(name = "discount_campaign_codes")
@Getter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
public class DiscountCampaignCodeEntity extends UuidV7Entity {
    @Column(nullable = false, updatable = false) private UUID revisionId;
    @Convert(converter = DiscountCampaignCodeHashConverter.class)
    @Column(nullable = false, updatable = false, length = 64, columnDefinition = "VARBINARY(64)") private String codeHash;
    @Column(nullable = false, updatable = false, length = 16) private String maskedCode;
    @Column(nullable = false, updatable = false) private UUID publishKey;
    @Column(nullable = false, updatable = false) private Long publishActor;
    @Column(nullable = false, updatable = false) private Long publishVersion;
    @Column(nullable = false, updatable = false) private Instant publishedAt;
    private UUID stopKey;
    private Long stopActor;
    private Long stopVersion;
    private Instant stoppedAt;

    public void stop(UUID key, long actor, long version, Instant now) {
        if (stopKey != null) throw new IllegalStateException("既に停止しています");
        stopKey = key;
        stopActor = actor;
        stopVersion = version;
        stoppedAt = now;
    }
}
