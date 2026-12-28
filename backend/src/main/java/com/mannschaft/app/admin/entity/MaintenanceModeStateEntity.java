package com.mannschaft.app.admin.entity;

import com.mannschaft.app.admin.SystemOperationMode;
import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Check;

import java.time.Instant;

/**
 * サービス全体の稼働モードの正本（1行だけの表）。
 *
 * <p>singletonKey の一意制約と CHECK で増行を禁止する。初期行（NORMAL）は migration が置く。</p>
 */
@Entity
@Table(name = "maintenance_mode_state", uniqueConstraints =
        @UniqueConstraint(name = "uq_maintenance_mode_state_singleton_key", columnNames = "singleton_key"))
@Check(name = "chk_maintenance_mode_state_singleton", constraints = "singleton_key = 1")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MaintenanceModeStateEntity extends UuidV7Entity {

    @Column(name = "singleton_key", nullable = false, updatable = false)
    private Byte singletonKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private SystemOperationMode mode;

    /** 切替の元になった予定（予定によらない即時切替と NORMAL では null。実施中の別モードへの即時切替では残す）。 */
    @Column(name = "schedule_id")
    private Long scheduleId;

    /** 運営向けの覚え書き。公開 API には出さない。 */
    @Column(columnDefinition = "TEXT")
    private String message;

    /** 切り替えた運営者（自動切替と初期行では null）。 */
    @Column(name = "changed_by")
    private Long changedBy;

    @Column(name = "changed_at", nullable = false)
    private Instant changedAt;

    /** 稼働モードを切り替える。 */
    public void change(SystemOperationMode newMode, Long newScheduleId, String newMessage,
                       Long newChangedBy, Instant now) {
        this.mode = newMode;
        this.scheduleId = newScheduleId;
        this.message = newMessage;
        this.changedBy = newChangedBy;
        this.changedAt = now;
    }
}
