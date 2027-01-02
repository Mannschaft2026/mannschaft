package com.mannschaft.app.billing.campaign.persistence;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import java.time.Instant;
import java.util.UUID;

/** 割引施策の永続化情報。 */
@Entity
@Table(name = "discount_campaigns")
@Getter
@SuperBuilder(toBuilder = true)
@NoArgsConstructor
public class DiscountCampaignEntity extends UuidV7Entity {
    @Column(nullable = false, length = 200) private String name;
    @Column(nullable = false, length = 20) private String status;
    private UUID currentRevisionId;
    @Version private long version;
    @Column(nullable = false, updatable = false) private UUID creationRequestId;
    @Column(nullable = false, updatable = false, length = 64) private String creationRequestHash;
    @Column(nullable = false) private Long createdBy;
    @Column(nullable = false) private Long updatedBy;
    @Column(nullable = false) private Instant createdAt;
    @Column(nullable = false) private Instant updatedAt;
    /** 下書きの最新条件を新しい不変版に差し替える。 */
    public void replaceDraft(String name, UUID revisionId, long actorId, Instant updatedAt) {
        if (!"DRAFT".equals(status)) {
            throw new IllegalStateException("下書き以外は更新できません");
        }
        this.name = java.util.Objects.requireNonNull(name);
        this.currentRevisionId = java.util.Objects.requireNonNull(revisionId);
        this.updatedBy = actorId;
        this.updatedAt = java.util.Objects.requireNonNull(updatedAt);
    }

    /** 同一施策の行ロックを保持した状態でのみ遷移する。 */
    public void changeLifecycle(String expectedStatus, String nextStatus, long actorId, Instant now) {
        if (!status.equals(expectedStatus) || !("DRAFT".equals(expectedStatus) && "PUBLISHED".equals(nextStatus)
                || "PUBLISHED".equals(expectedStatus) && "STOPPED".equals(nextStatus))) {
            throw new IllegalStateException("施策の状態が変わりました");
        }
        status = nextStatus;
        updatedBy = actorId;
        updatedAt = java.util.Objects.requireNonNull(now);
    }
}
