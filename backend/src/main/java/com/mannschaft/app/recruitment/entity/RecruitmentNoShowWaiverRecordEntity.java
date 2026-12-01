package com.mannschaft.app.recruitment.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.UUID;

/** 元の欠席記録が物理削除された後も、選択した NO_SHOW ID の集計除外を保持する。 */
@Entity
@Table(name = "recruitment_no_show_waiver_records",
        indexes = @Index(name = "idx_rnswr_waiver", columnList = "waiver_id"),
        uniqueConstraints = @UniqueConstraint(name = "uk_rnswr_record", columnNames = "no_show_record_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class RecruitmentNoShowWaiverRecordEntity extends UuidV7Entity {

    @Column(name = "waiver_id", nullable = false, updatable = false)
    private UUID waiverId;

    @Column(name = "no_show_record_id", nullable = false, updatable = false)
    private Long noShowRecordId;

    public RecruitmentNoShowWaiverRecordEntity(UUID waiverId, Long noShowRecordId) {
        this.waiverId = waiverId;
        this.noShowRecordId = noShowRecordId;
    }
}
