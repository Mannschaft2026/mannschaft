package com.mannschaft.app.shift.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import com.mannschaft.app.shift.ShiftOverlapPurgeAction;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * 同一シフト表内の重なり割当の一回きり削除（CMP-261125-2115・マスター裁定 R2/R3）の記録表。
 *
 * <p>1 行 = 重なりで負けた（slot, user）1 組。主キーは UUIDv7（Java 側で採番。原則 6）、
 * {@code UNIQUE(slot_id, user_id)} で再実行しても二重に記録しない（冪等）。クロスドメイン FK は張らない。</p>
 *
 * <p>DDL は {@code V277.20261202030245__create_shift_overlap_assignment_purges.sql}。処理本体は
 * {@code ShiftOverlapAssignmentPurgeService}、運用手順は {@code docs/operations/shift_overlap_assignment_purge.md}。</p>
 */
@Entity
@Table(name = "shift_overlap_assignment_purges",
        uniqueConstraints = @UniqueConstraint(name = "uq_soap_slot_user", columnNames = {"slot_id", "user_id"}),
        indexes = @Index(name = "idx_soap_schedule", columnList = "schedule_id"))
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class ShiftOverlapAssignmentPurgeEntity extends UuidV7Entity {

    /** 割当を外した（外すはずだった）枠。 */
    @Column(name = "slot_id", nullable = false)
    private Long slotId;

    /** 外した（外すはずだった）ユーザー。FK なし。 */
    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "schedule_id", nullable = false)
    private Long scheduleId;

    /** 実行時のシフト表の状態。 */
    @Column(name = "schedule_status", nullable = false, length = 20)
    private String scheduleStatus;

    /** 重なりの相手として残した枠（代表 1 件）。 */
    @Column(name = "kept_slot_id", nullable = false)
    private Long keptSlotId;

    @Column(name = "slot_date", nullable = false)
    private LocalDate slotDate;

    @Column(name = "start_time", nullable = false)
    private LocalTime startTime;

    @Column(name = "end_time", nullable = false)
    private LocalTime endTime;

    @Column(name = "ends_next_day", nullable = false)
    private boolean endsNextDay;

    /** 外す前の枠の割当 JSON（復元の手がかり。復元は「今の JSON に無ければ足す」に限る）。 */
    @Column(name = "original_assigned_user_ids", nullable = false, columnDefinition = "JSON")
    private String originalAssignedUserIds;

    @Enumerated(EnumType.STRING)
    @Column(name = "action", nullable = false, length = 20)
    private ShiftOverlapPurgeAction action;

    /** RECORDED_ONLY の理由（PAST_DATE / ARCHIVED）。PURGED では null。 */
    @Column(name = "recorded_only_reason", length = 20)
    private String recordedOnlyReason;

    @Column(name = "assignment_rows_revoked", nullable = false)
    private int assignmentRowsRevoked;

    @Column(name = "swaps_cancelled", nullable = false)
    private int swapsCancelled;

    @Column(name = "change_requests_expired", nullable = false)
    private int changeRequestsExpired;

    @Column(name = "consumptions_cancelled", nullable = false)
    private int consumptionsCancelled;

    /** 締め済み（CONFIRMED）で触らなかった予算消化の件数。 */
    @Column(name = "consumptions_confirmed_left", nullable = false)
    private int consumptionsConfirmedLeft;

    @Column(name = "todos_cancelled", nullable = false)
    private int todosCancelled;

    /**
     * 予算消化・ToDo の後始末（別ドメインの Service 経由。枠の TX のコミット後に行う）を終えた日時。
     * PURGED で null の行は、再実行時に続きから後始末する。RECORDED_ONLY は後始末をしないので常に null。
     */
    @Column(name = "aftermath_completed_at")
    private Instant aftermathCompletedAt;

    /** 復元した日時。未復元は null。 */
    @Column(name = "restored_at")
    private Instant restoredAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * 後始末（予算消化・ToDo）の結果を記録し、完了にする。
     *
     * @param consumptionsCancelledCount     取り消した PLANNED 予算消化の件数
     * @param consumptionsConfirmedLeftCount 締め済みで触らなかった予算消化の件数
     * @param todosCancelledCount            取り消した個人 ToDo の件数
     * @param completedAt                    完了日時
     */
    public void completeAftermath(int consumptionsCancelledCount, int consumptionsConfirmedLeftCount,
                                  int todosCancelledCount, Instant completedAt) {
        this.consumptionsCancelled += consumptionsCancelledCount;
        this.consumptionsConfirmedLeft = consumptionsConfirmedLeftCount;
        this.todosCancelled += todosCancelledCount;
        this.aftermathCompletedAt = completedAt;
    }

    /** 復元した（いまの JSON にこの人を足した）ことを記録する。 */
    public void markRestored(Instant restoredAtValue) {
        this.restoredAt = restoredAtValue;
    }
}
