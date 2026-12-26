package com.mannschaft.app.common.scopelifecycle;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

/**
 * スコープの論理削除・保存を直列化する技術的なロック行のマッピング。
 *
 * <p>読み書きは {@link ScopeLifecycleLockService} の native SQL のみで行う。Flyway と
 * {@code ddl-auto=create} の双方で同じ主キー・一意制約・列を作り、世代の DEFAULT も一致させる。
 * 排他を共有するキーは {@code (scope_kind, scope_id)}。generation は論理削除専用であり、
 * アーカイブ・解除を含めない。論理削除後もロック行と世代は残す。</p>
 */
@Entity
@Table(name = "scope_lifecycle_locks", uniqueConstraints =
        @UniqueConstraint(name = "uq_scope_lifecycle_locks_scope", columnNames = {"scope_kind", "scope_id"}))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class ScopeLifecycleLockEntity extends UuidV7Entity {

    @Column(name = "scope_kind", nullable = false, length = 12)
    private String scopeKind;

    @Column(name = "scope_id", nullable = false, columnDefinition = "BIGINT UNSIGNED")
    private Long scopeId;

    @Column(name = "generation", nullable = false, columnDefinition = "BIGINT NOT NULL DEFAULT 0")
    private long generation;
}
