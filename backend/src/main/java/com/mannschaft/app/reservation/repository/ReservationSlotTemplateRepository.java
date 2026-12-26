package com.mannschaft.app.reservation.repository;

import com.mannschaft.app.reservation.entity.ReservationSlotTemplateEntity;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 週間テンプレートリポジトリ（F03.4.2 §5.1）。
 */
public interface ReservationSlotTemplateRepository extends JpaRepository<ReservationSlotTemplateEntity, UUID> {

    /**
     * チームのテンプレ行数を数える（上限 500 行判定・RESERVATION_037）。
     */
    long countByTeamId(Long teamId);

    /**
     * チームの全テンプレを取得する（一覧表示用。並び順は Service 層で曜日→開始時刻に整列）。
     */
    List<ReservationSlotTemplateEntity> findByTeamId(Long teamId);

    /**
     * チームの active テンプレを取得する（生成対象の列挙・§5.2）。
     */
    List<ReservationSlotTemplateEntity> findByTeamIdAndIsActiveTrue(Long teamId);

    /**
     * ID とチーム ID でテンプレを取得する（IDOR 秘匿: 他チームは 404=RESERVATION_036）。
     */
    Optional<ReservationSlotTemplateEntity> findByIdAndTeamId(UUID id, Long teamId);

    /**
     * 指定ラインを対象とする active テンプレを取得する（ライン削除フロー手順1の生成停止・§5.5）。
     */
    List<ReservationSlotTemplateEntity> findByLineIdAndIsActiveTrue(Long lineId);

    /**
     * active テンプレを 1 行以上持つ全チーム ID を列挙する（日次バッチの対象チーム・§5.4）。
     */
    @Query("SELECT DISTINCT t.teamId FROM ReservationSlotTemplateEntity t WHERE t.isActive = true")
    List<Long> findDistinctActiveTeamIds();

    /**
     * 担当者の警告の確保・解除の前に、対象のテンプレの行を ID の昇順で行ロックして読む（CMP-261216-1048 PR-3）。
     *
     * <p>呼び出し側（{@code ReservationTemplateStaffWarningService}）の REQUIRES_NEW の中で使う。ロックを ID の昇順で取るので、
     * 並行する二つの生成の間でデッドロックしない。テンプレの更新（担当者の変更・解除）とも同じ行で直列になる。</p>
     *
     * @param ids テンプレ ID の BINARY(16) 表現（{@code UuidV7Entity} と同じ MSB→LSB）
     * @return {@code [id(byte[]), staff_user_id(Number|null), staff_warning_notified_at(Timestamp|LocalDateTime|null)]}
     */
    @Query(value = "SELECT id, staff_user_id, staff_warning_notified_at FROM reservation_slot_templates "
            + "WHERE team_id = :teamId AND id IN (:ids) ORDER BY id FOR UPDATE", nativeQuery = true)
    List<Object[]> lockForStaffWarning(@Param("teamId") Long teamId, @Param("ids") Collection<byte[]> ids);

    /**
     * 担当者の警告の通知を確保する（列が NULL の行だけ、UTC の壁時計で立てる。CMP-261216-1048 PR-3）。
     *
     * @return 立てた行数
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE reservation_slot_templates SET staff_warning_notified_at = UTC_TIMESTAMP(6) "
            + "WHERE team_id = :teamId AND id IN (:ids) AND staff_warning_notified_at IS NULL", nativeQuery = true)
    int claimStaffWarning(@Param("teamId") Long teamId, @Param("ids") Collection<byte[]> ids);

    /**
     * 担当者の警告の通知済みの印を NULL へ戻す（担当者が直された・外された・その人が再び担当者になれる状態に戻った。CMP-261216-1048 PR-3）。
     *
     * <p>テンプレの更新と同じトランザクションで呼ぶ（後続の検証で失敗すれば担当者と一緒にロールバックされる）。
     * 実行前に保留中の変更を書き出す（{@code flushAutomatically}）。永続化コンテキストは消さない（更新の応答が使うため）。</p>
     *
     * @return NULL へ戻した行数
     */
    @Modifying(flushAutomatically = true)
    @Query(value = "UPDATE reservation_slot_templates SET staff_warning_notified_at = NULL "
            + "WHERE team_id = :teamId AND id IN (:ids) AND staff_warning_notified_at IS NOT NULL", nativeQuery = true)
    int resetStaffWarning(@Param("teamId") Long teamId, @Param("ids") Collection<byte[]> ids);
}
