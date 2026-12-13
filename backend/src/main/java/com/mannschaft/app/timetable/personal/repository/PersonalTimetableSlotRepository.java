package com.mannschaft.app.timetable.personal.repository;

import com.mannschaft.app.timetable.personal.entity.PersonalTimetableSlotEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

/**
 * F03.15 個人時間割コマリポジトリ。
 */
public interface PersonalTimetableSlotRepository extends JpaRepository<PersonalTimetableSlotEntity, Long> {

    /**
     * 個人時間割 ID でコマを全件取得（曜日→時限順）。
     */
    List<PersonalTimetableSlotEntity> findByPersonalTimetableIdOrderByDayOfWeekAscPeriodNumberAsc(
            Long personalTimetableId);

    /**
     * 個人時間割 ID + 曜日でコマを取得（時限順）。
     */
    List<PersonalTimetableSlotEntity> findByPersonalTimetableIdAndDayOfWeekOrderByPeriodNumberAsc(
            Long personalTimetableId, String dayOfWeek);

    /**
     * 個人時間割 ID 群 + 曜日でコマを一括取得（ダッシュボード N+1 解消用。時限順）。
     */
    List<PersonalTimetableSlotEntity> findByPersonalTimetableIdInAndDayOfWeekOrderByPeriodNumberAsc(
            java.util.Collection<Long> personalTimetableIds, String dayOfWeek);

    /**
     * 個人時間割 ID 群でコマを全件一括取得（ダッシュボード N+1 解消用。曜日→時限順）。
     */
    List<PersonalTimetableSlotEntity> findByPersonalTimetableIdInOrderByDayOfWeekAscPeriodNumberAsc(
            java.util.Collection<Long> personalTimetableIds);

    /**
     * 個人時間割 ID でコマを一括削除。
     */
    @Modifying
    @Query("DELETE FROM PersonalTimetableSlotEntity s WHERE s.personalTimetableId = :pid")
    void deleteByPersonalTimetableId(@Param("pid") Long personalTimetableId);

    /**
     * 個人時間割 ID + 曜日でコマを一括削除。日次の差し替えで使用。
     */
    @Modifying
    @Query("DELETE FROM PersonalTimetableSlotEntity s "
            + "WHERE s.personalTimetableId = :pid AND s.dayOfWeek = :dow")
    void deleteByPersonalTimetableIdAndDayOfWeek(
            @Param("pid") Long personalTimetableId,
            @Param("dow") String dayOfWeek);

    /**
     * コマ数カウント（上限チェック用）。
     */
    long countByPersonalTimetableId(Long personalTimetableId);

    /**
     * Phase 4: linked_timetable_id を持つコマを全取得（休講自動カレンダー反映用）。
     */
    List<PersonalTimetableSlotEntity> findByLinkedTimetableId(Long linkedTimetableId);

    /**
     * Phase 4: linked_team_id を持つコマを全取得（脱退時のリンク自動解除用）。
     */
    List<PersonalTimetableSlotEntity> findByLinkedTeamId(Long linkedTeamId);

    /**
     * Phase 4: linked_team_id を持つ自分のコマを取得（ユーザーの脱退時クリーンアップ用）。
     */
    @Query("SELECT s FROM PersonalTimetableSlotEntity s "
            + "JOIN PersonalTimetableEntity pt ON pt.id = s.personalTimetableId "
            + "WHERE pt.userId = :userId AND s.linkedTeamId = :teamId AND pt.deletedAt IS NULL")
    List<PersonalTimetableSlotEntity> findByLinkedTeamIdAndOwnerUserId(
            @Param("userId") Long userId, @Param("teamId") Long teamId);

    /**
     * CMP-261124-0159 PR-RC: 脱退・除名・降格に伴い、所有者の個人時間割のうち当該チームへリンクしているコマのリンクを解除する。
     *
     * <p>条件付きの UPDATE（所有者とリンク先チームが今も一致する行だけ）で行う。UPDATE は最新の確定行を読む（ロックつきの読み取り）ため、
     * 発行元のトランザクションの古いスナップショットに依らず、並行して確定したリンクも解除する。コマ自体とメモは保持する
     * （{@link PersonalTimetableSlotEntity#unlink()} と同じ 3 列だけを NULL にする）。発行元のトランザクションの中で呼ばれるので、
     * 永続化コンテキストは消去しない（発行元が管理中の行を切り離さない）。</p>
     *
     * @return 解除したコマの数
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE personal_timetable_slots s JOIN personal_timetables pt ON pt.id = s.personal_timetable_id "
            + "SET s.linked_team_id = NULL, s.linked_timetable_id = NULL, s.linked_slot_id = NULL, "
            + "s.updated_at = UTC_TIMESTAMP() "
            + "WHERE pt.user_id = :userId AND s.linked_team_id = :teamId AND pt.deleted_at IS NULL", nativeQuery = true)
    int unlinkTeamForOwner(@Param("userId") Long userId, @Param("teamId") Long teamId);
}
