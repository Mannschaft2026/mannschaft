package com.mannschaft.app.billing.campaign.persistence;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.experimental.SuperBuilder;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "discount_campaigns")
@Getter
@Setter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
public class DiscountCampaignEntity extends UuidV7Entity {
    @Column(nullable = false, length = 200) private String name;
    @Column(nullable = false, length = 20) private String status;
    private UUID currentRevisionId;
    @Version private long version;
    @Column(nullable = false) private Long createdBy;
    @Column(nullable = false) private Long updatedBy;
    @Column(nullable = false) private Instant createdAt;
    @Column(nullable = false) private Instant updatedAt;
}
