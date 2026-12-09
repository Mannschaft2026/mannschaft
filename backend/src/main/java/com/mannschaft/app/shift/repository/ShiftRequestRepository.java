package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.ShiftPreference;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * シフト希望リポジトリ。
 */
public interface ShiftRequestRepository extends JpaRepository<ShiftRequestEntity, Long>,
        JpaSpecificationExecutor<ShiftRequestEntity>, ShiftRequestRepositoryCustom {

    /**
     * スケジュールの全希望を取得する。
     */
    List<ShiftRequestEntity> findByScheduleIdOrderBySlotDateAsc(Long scheduleId);

    /**
     * スケジュールとユーザーで希望を取得する。
     */
    List<ShiftRequestEntity> findByScheduleIdAndUserId(Long scheduleId, Long userId);

    /**
     * スケジュールと日付で希望を取得する。
     */
    List<ShiftRequestEntity> findByScheduleIdAndSlotDate(Long scheduleId, LocalDate slotDate);

    /**
     * 親スケジュールの排他ロック後、RR の古い snapshot に依存せず生存希望の存在を調べる。
     * 全件取得・集計はせず、先行して commit した提出も current read で確認する。
     */
    @Query(value = """
            SELECT id FROM shift_requests
            WHERE schedule_id = :scheduleId AND slot_id = :slotId AND deleted_at IS NULL
            LIMIT 1 FOR UPDATE
            """, nativeQuery = true)
    Optional<Long> findLiveIdBySlotForUpdate(@Param("scheduleId") Long scheduleId,
                                           @Param("slotId") Long slotId);

    /**
     * 親ロック下で同枠の生存希望の日付だけを一括変更する。日単位・削除済み希望は保持する。
     * updated_at の自己代入は本番DDLの ON UPDATE CURRENT_TIMESTAMP による内容更新日時の変更を防ぐ。
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_requests SET slot_date = :slotDate, updated_at = updated_at
            WHERE schedule_id = :scheduleId AND slot_id = :slotId AND deleted_at IS NULL
            """, nativeQuery = true)
    int moveLiveSlotRequests(@Param("scheduleId") Long scheduleId,
                             @Param("slotId") Long slotId,
                             @Param("slotDate") LocalDate slotDate);

    /**
     * スケジュール・ユーザー・<b>枠</b>で希望を検索する（枠単位の重複チェック用。設計 §11.5.1）。
     *
     * <p>同一日に枠が複数あるとき、希望は<b>枠ごとに 1 件</b>成立する。</p>
     */
    Optional<ShiftRequestEntity> findByScheduleIdAndUserIdAndSlotId(Long scheduleId, Long userId, Long slotId);

    /**
     * スケジュール・ユーザー・日付で<b>日単位希望</b>（{@code slotId IS NULL}）を検索する
     *（重複チェック用。設計 §11.5.1「{@code slotId} が NULL の日単位希望は従来どおり日で判定」）。
     */
    Optional<ShiftRequestEntity> findByScheduleIdAndUserIdAndSlotIdIsNullAndSlotDate(
            Long scheduleId, Long userId, LocalDate slotDate);

    /**
     * スケジュールの希望提出ユーザー数を取得する。
     */
    long countDistinctUserIdByScheduleId(Long scheduleId);

    /** 現役 MEMBER 候補に含まれる希望提出者だけを数える。 */
    @Query("SELECT COUNT(DISTINCT r.userId) FROM ShiftRequestEntity r "
            + "WHERE r.scheduleId = :scheduleId AND r.userId IN :memberIds")
    long countSubmittedMembersByScheduleId(@Param("scheduleId") Long scheduleId,
                                           @Param("memberIds") List<Long> memberIds);

    /**
     * ユーザーの全希望を取得する。
     */
    List<ShiftRequestEntity> findByUserIdOrderBySlotDateDesc(Long userId);

    /** 認証主体の提出履歴専用。削除済みも含むが、必ず本人のIDへ束縛する。 */
    @Query(value = """
            SELECT r.* FROM shift_requests r
            WHERE r.user_id = :userId
              AND (r.deleted_at IS NULL OR r.delete_reason = 'PARENT_DELETED')
            ORDER BY r.slot_date DESC
            """,
            nativeQuery = true)
    List<ShiftRequestEntity> findHistoryByUserIdIncludingDeleted(@Param("userId") Long userId);

    /** 親削除のみの連鎖。提出日時・希望値・更新日時は保持する。 */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_requests r
            SET r.deleted_at = (SELECT sc.deleted_at FROM shift_schedules sc WHERE sc.id = :scheduleId),
                r.delete_reason = 'PARENT_DELETED',
                r.updated_at = r.updated_at
            WHERE r.schedule_id = :scheduleId AND r.deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteByScheduleId(@Param("scheduleId") Long scheduleId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_requests r
            JOIN shift_slots s ON s.id = r.slot_id
            SET r.deleted_at = s.deleted_at, r.delete_reason = 'SLOT_DELETED', r.updated_at = r.updated_at
            WHERE r.slot_id = :slotId AND r.deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteBySlotId(@Param("slotId") Long slotId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_requests
            SET deleted_at = UTC_TIMESTAMP(), delete_reason = 'WITHDRAWN', updated_at = updated_at
            WHERE id = :requestId AND deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteById(@Param("requestId") Long requestId);

    /**
     * シフト管理者によるメンバーの希望の削除（CMP-261204-2259）。本人の取り下げ（{@code WITHDRAWN}）と区別するため
     * 削除理由を {@code ADMIN_DELETED} にし、最後に操作した管理者・日時を残す。時刻列は JPA を迂回するので
     * Java 側から束縛せず {@code UTC_TIMESTAMP()}（{@code deleted_at} と同じ瞬間の基準）で書く。
     */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_requests
            SET deleted_at = UTC_TIMESTAMP(), delete_reason = 'ADMIN_DELETED',
                input_source = 'ADMIN', admin_input_by = :adminUserId, admin_input_at = UTC_TIMESTAMP(),
                updated_at = updated_at
            WHERE id = :requestId AND deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteByIdAsAdmin(@Param("requestId") Long requestId,
                              @Param("adminUserId") Long adminUserId);

    /**
     * スケジュール単位で管理者入力の希望件数を数える（CMP-261204-2259。統計で本人入力と区別するため）。
     */
    @Query("SELECT COUNT(r) FROM ShiftRequestEntity r "
            + "WHERE r.scheduleId = :scheduleId "
            + "AND r.inputSource = com.mannschaft.app.shift.ShiftRequestInputSource.ADMIN")
    long countAdminInputByScheduleId(@Param("scheduleId") Long scheduleId);

    /**
     * 退会30日後の強匿名化（CMP-261204-2259）: 完全削除された管理者への紐付けだけを断つ。
     * 管理者入力の印（{@code input_source = 'ADMIN'}）と日時は業務記録として残す。削除済みの行も対象にする。
     */
    @Modifying
    @Query(value = "UPDATE shift_requests SET admin_input_by = NULL, updated_at = updated_at "
            + "WHERE admin_input_by = :userId", nativeQuery = true)
    int clearAdminInputBy(@Param("userId") Long userId);

    /**
     * スケジュールと preference で希望件数を集計する（v2: 5 段階集計用）。
     */
    long countByScheduleIdAndPreference(Long scheduleId, ShiftPreference preference);

    /**
     * スケジュール単位で preference 別の希望件数を 1 クエリで集計する（v2: 5 段階集計用）。
     *
     * <p>戻り値は {@code [preference, count]} の配列リスト。カテゴリ別件数は
     * Service 層で Map に詰め替えて利用する。</p>
     */
    @Query("SELECT r.preference AS preference, COUNT(r) AS cnt "
            + "FROM ShiftRequestEntity r "
            + "WHERE r.scheduleId = :scheduleId "
            + "GROUP BY r.preference")
    List<Object[]> countByPreferenceForSchedule(@Param("scheduleId") Long scheduleId);

    /**
     * 指定スケジュール ID の希望を物理削除する（ARCHIVED 30 日後クリーンアップ用）。
     */
    @Modifying
    @Query(value = "DELETE FROM shift_requests WHERE schedule_id IN (:scheduleIds)", nativeQuery = true)
    int deleteByScheduleIds(@Param("scheduleIds") List<Long> scheduleIds);
}
