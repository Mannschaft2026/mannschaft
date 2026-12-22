package com.mannschaft.app.recruitment.entity;

import com.mannschaft.app.recruitment.RecruitmentDistributionTargetType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * F03.11 募集型予約: 配信対象エンティティ。
 * 募集ごとの新着配信スコープ設定を管理する (Phase 2)。
 * 設計書 §3.7 recruitment_distribution_targets テーブル参照。
 */
@Entity
@Table(name = "recruitment_distribution_targets", uniqueConstraints = @UniqueConstraint(
        name = "uk_rdt_listing_type", columnNames = {"listing_id", "target_type"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder
public class RecruitmentDistributionTargetEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "listing_id", nullable = false)
    private Long listingId;

    @Enumerated(EnumType.STRING)
    @Column(name = "target_type", nullable = false, length = 20)
    private RecruitmentDistributionTargetType targetType;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        this.createdAt = LocalDateTime.now();
    }
}
