package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.ShiftAssignmentStatus;
import com.mannschaft.app.shift.entity.ShiftAssignmentEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * シフト割当<b>履歴</b>リポジトリ。
 *
 * <p><b>この表は現在の割当状態の正本ではない（CMP-260908-2117）。</b>
 * 現在誰がどの枠に入っているかは {@code shift_slots.assigned_user_ids} が正本であり、
 * 本表は「誰がいつどの戦略で割り当て・解除したか」を残す監査・履歴用である
 *（設計 {@code docs/features/F03.5_shift/01_db_design.md}）。</p>
 *
 * <p>かつて「自分のシフト」「今後の予定」「充足サマリー」が本表の
 * {@code status = CONFIRMED} を現在状態として引いており、同表に書き込むのが
 * 自動割当だけだったため、手動割当が読み出し側にまったく現れなかった。
 * これらの読み出しは JSON 列側へ移したため、本表を状態問い合わせに使うクエリは
 * <b>意図的に置いていない</b>。追加する場合は正本の役割分担を崩さないか確認すること。</p>
 */
public interface ShiftAssignmentRepository extends JpaRepository<ShiftAssignmentEntity, Long> {

    /** 削除済み枠を含む親配下の全履歴を保全したまま論理削除する。 */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_slots s FORCE INDEX (idx_sslot_schedule_date)
            STRAIGHT_JOIN shift_assignments a FORCE INDEX (idx_shift_assignments_slot_id) ON a.slot_id = s.id
            SET a.deleted_at = (SELECT sc.deleted_at FROM shift_schedules sc WHERE sc.id = :scheduleId),
                a.version = a.version + 1,
                a.updated_at = a.updated_at
            WHERE s.schedule_id = :scheduleId AND a.deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteByScheduleId(@Param("scheduleId") Long scheduleId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_assignments a
            JOIN shift_slots s ON s.id = a.slot_id
            SET a.deleted_at = s.deleted_at, a.version = a.version + 1, a.updated_at = a.updated_at
            WHERE a.slot_id = :slotId AND a.deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteBySlotId(@Param("slotId") Long slotId);

    /**
     * 実行履歴IDに紐づく割当一覧を取得する。
     */
    List<ShiftAssignmentEntity> findAllByRunId(Long runId);

    List<ShiftAssignmentEntity> findAllByRunIdInAndStatus(Collection<Long> runIds, ShiftAssignmentStatus status);

    @Lock(LockModeType.PESSIMISTIC_READ)
    Optional<ShiftAssignmentEntity> findFirstByRunIdAndStatus(Long runId, ShiftAssignmentStatus status);

    /**
     * スロットIDに紐づく割当一覧を取得する。
     */
    List<ShiftAssignmentEntity> findAllBySlotId(Long slotId);

}
