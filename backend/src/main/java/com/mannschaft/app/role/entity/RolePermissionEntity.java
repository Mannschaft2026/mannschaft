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
 * <p>(role_id, permission_id) の一意制約は Flyway {@code V2.005__create_role_permissions_table.sql} の
 * {@code uq_role_permissions} と同じものを宣言する。test プロファイルは schema を Entity から作るため、
 * 宣言が無いと本番では入り得ない重複行が入り、権限解決（{@code Collectors.toMap}）が 500 になる。</p>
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
