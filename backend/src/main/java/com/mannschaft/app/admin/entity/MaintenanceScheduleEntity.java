package com.mannschaft.app.admin.entity;

import com.mannschaft.app.admin.MaintenanceMode;
import com.mannschaft.app.admin.MaintenanceStatus;
import com.mannschaft.app.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.time.Instant;
import java.time.LocalDateTime;

/**
 * メンテナンススケジュールエンティティ。計画メンテナンスの管理を行う。
 */
@Entity(name = "AdminMaintenanceScheduleEntity")
@Table(name = "maintenance_schedules")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class MaintenanceScheduleEntity extends BaseEntity {

    @Column(nullable = false, length = 200)
    private String title;

    @Column(columnDefinition = "TEXT")
    private String message;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private MaintenanceMode mode = MaintenanceMode.MAINTENANCE;

    @Column(nullable = false)
    private LocalDateTime startsAt;

    @Column(nullable = false)
    private LocalDateTime endsAt;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private MaintenanceStatus status = MaintenanceStatus.SCHEDULED;

    @Column(nullable = false)
    private Long createdBy;

    /** 予定を登録した時刻。登録時の事前通知の基準で、null の予定には登録時の通知を送らない。 */
    private Instant registeredNoticeBaseAt;

    /** 開始日時を最後に決めた時刻。これ以前に過ぎていた回は送らない。null は十分前とみなす。 */
    private Instant startsAtDecidedAt;

    /**
     * メンテナンス情報を更新する。
     */
    public void update(String title, String message, MaintenanceMode mode,
                       LocalDateTime startsAt, LocalDateTime endsAt) {
        this.title = title;
        this.message = message;
        this.mode = mode;
        this.startsAt = startsAt;
        this.endsAt = endsAt;
    }

    /**
     * 開始日時を決めた時刻を記録する。事前通知の残りの回は、この時刻より後に来るものだけを送る。
     */
    public void startsAtDecidedAt(Instant decidedAt) {
        this.startsAtDecidedAt = decidedAt;
    }

    /**
     * ステータスを変更する。
     */
    public void changeStatus(MaintenanceStatus newStatus) {
        this.status = newStatus;
    }
}
