package com.mannschaft.app.auth.entity;

import com.mannschaft.app.gdpr.PersonalData;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
import java.util.UUID;

/**
 * 監査ログエンティティ。ユーザー操作の監査証跡を記録する（イミュータブル）。
 */
@PersonalData(category = "audit_logs")
@Entity
@Table(name = "audit_logs", uniqueConstraints = @UniqueConstraint(
        name = "uq_audit_logs_source_event_created", columnNames = {"source_event_id", "created_at"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class AuditLogEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** 操作を行ったユーザー。システムバッチの場合は null。 */
    private Long userId;

    /** 操作の対象ユーザー。管理者操作（凍結・ロール変更等）の場合に設定。 */
    private Long targetUserId;

    /** 操作が行われたチームコンテキスト。チームスコープ外の操作は null。 */
    private Long teamId;

    /** 操作が行われた組織コンテキスト。組織スコープ外の操作は null。 */
    private Long organizationId;

    @Column(nullable = false, length = 100)
    private String eventType;

    @Column(length = 45)
    private String ipAddress;

    @Column(length = 500)
    private String userAgent;

    /** SHA-256(refresh_token_jti)。未認証イベントは null。 */
    @Column(length = 64)
    private String sessionHash;

    @Column(columnDefinition = "JSON")
    private String metadata;

    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /** 確実配信から記録した監査の再配信を識別する。既存の通常監査はNULL。 */
    @Column(name = "source_event_id", columnDefinition = "BINARY(16)", updatable = false)
    private UUID sourceEventId;

    @PrePersist
    protected void onCreate() {
        if (this.createdAt == null) {
            this.createdAt = LocalDateTime.now();
        }
    }
}
