package com.mannschaft.app.role.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * ロール−パーミッション関連エンティティ。ロールに紐づくパーミッションを管理する。
 *
 * <p>一意制約 {@code uq_role_permissions (role_id, permission_id)} は本番スキーマ（V2.005）と同じものを宣言する。
 * test プロファイルは ddl-auto: create でエンティティからスキーマを作るため、宣言が無いと一意制約が無いまま
 * 同じ (role, permission) の行が重複して入り、{@code ON DUPLICATE KEY UPDATE} の seed が上書きにならず
 * 重複行を作る（MEMBER 天井の読み出しが Duplicate key で 500 になった CI 事故の根本原因）。</p>
 */
@Entity
@Table(name = "role_permissions", uniqueConstraints = @UniqueConstraint(
        name = "uq_role_permissions", columnNames = {"role_id", "permission_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class RolePermissionEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long roleId;

    @Column(nullable = false)
    private Long permissionId;

    @Column(nullable = false)
    private Boolean isDefault;

    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        this.createdAt = LocalDateTime.now();
    }
}
