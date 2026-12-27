package com.mannschaft.app.incident.entity;

import com.mannschaft.app.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.ColumnDefault;
import org.hibernate.annotations.SQLRestriction;

import java.time.LocalDateTime;

/**
 * インシデントカテゴリエンティティ。
 */
@Entity
@Table(name = "incident_categories")
@SQLRestriction("deleted_at IS NULL")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class IncidentCategoryEntity extends BaseEntity {

    @Column(nullable = false, length = 50)
    private String scopeType;

    @Column(nullable = false)
    private Long scopeId;

    @Column(nullable = false, length = 100)
    private String name;

    @Column(length = 500)
    private String description;

    /** アイコン（絵文字またはアイコン名） */
    @Column(length = 30)
    private String icon;

    /** テーマカラー（#RRGGBB） */
    @Column(length = 7)
    private String color;

    @Column(nullable = false)
    @Builder.Default
    private Integer slaHours = 72;

    @Column(nullable = false)
    @Builder.Default
    private Boolean isActive = true;

    /** 一覧の表示順（昇順） */
    @Column(nullable = false)
    @ColumnDefault("0")
    @Builder.Default
    private Integer sortOrder = 0;

    @Column(nullable = false)
    private Long createdBy;

    @Version
    private Long version;

    private LocalDateTime deletedAt;

    /**
     * 論理削除を行う。
     */
    public void softDelete() {
        this.deletedAt = LocalDateTime.now();
    }

    /**
     * カテゴリを無効化する。
     */
    public void deactivate() {
        this.isActive = false;
    }

    /**
     * カテゴリを有効化する。
     */
    public void activate() {
        this.isActive = true;
    }

    /**
     * カテゴリ名を変更する。
     */
    public void rename(String name) {
        this.name = name;
    }

    /**
     * 表示用の説明・アイコン・テーマカラーを設定する。null は未設定を表す。
     */
    public void updateAppearance(String description, String icon, String color) {
        this.description = description;
        this.icon = icon;
        this.color = color;
    }

    /**
     * 表示順を変更する。
     */
    public void updateSortOrder(int sortOrder) {
        this.sortOrder = sortOrder;
    }

    /**
     * SLA時間を更新する。
     */
    public void updateSlaHours(int slaHours) {
        this.slaHours = slaHours;
    }
}
