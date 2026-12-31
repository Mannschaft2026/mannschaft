package com.mannschaft.app.notification.entity;

import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.NotificationScopeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * 通知エンティティ。ユーザーへの通知情報を管理する。
 */
@Entity
@Table(name = "notifications")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class NotificationEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    /** テナントシャーディング布石。NULL許容（既存データ後方互換）。クロスドメインFKは持たない。 */
    @Column(name = "organization_id")
    private Long organizationId;

    @Column(nullable = false, length = 50)
    private String notificationType;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    @Builder.Default
    private NotificationPriority priority = NotificationPriority.NORMAL;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(length = 1000)
    private String body;

    @Column(nullable = false, length = 50)
    private String sourceType;

    private Long sourceId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private NotificationScopeType scopeType;

    private Long scopeId;

    @Column(length = 500)
    private String actionUrl;

    private Long actorId;

    @Column(nullable = false)
    @Builder.Default
    private Boolean isRead = false;

    private LocalDateTime readAt;

    @Column(columnDefinition = "JSON")
    private String channelsSent;

    /**
     * 使わない旧列（CMP-261231-2120）。スヌーズの正本は受信箱（F04.11）の {@code inbox_item_states}。
     * 新しく書き込まない。列の削除は別の変更で行う。
     */
    private LocalDateTime snoozedUntil;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        this.createdAt = LocalDateTime.now();
    }

    /**
     * 通知を既読にする。
     */
    public void markAsRead() {
        this.isRead = true;
        this.readAt = LocalDateTime.now();
    }

    /**
     * 通知を未読に戻す。
     */
    public void markAsUnread() {
        this.isRead = false;
        this.readAt = null;
    }

    /**
     * 既読状態かどうかを判定する。
     *
     * @return 既読の場合 true
     */
    public boolean isAlreadyRead() {
        return Boolean.TRUE.equals(this.isRead);
    }
}
