package com.mannschaft.app.shift.repository;

import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * シフト枠リポジトリ。
 */
public interface ShiftSlotRepository extends JpaRepository<ShiftSlotEntity, Long> {

    /**
     * 枠の所属スケジュール ID だけを読む（エンティティを永続化コンテキストに載せない。CMP-261010-1432 P）。
     *
     * <p>枠間移動は「親スケジュールを FOR UPDATE → 両枠を FOR UPDATE」の順でロックする（既存の枠更新と同じ
     * 親→子の順序でデッドロックを避ける）。親の ID を知るために枠エンティティを先に読むと、後の FOR UPDATE が
     * 永続化コンテキスト上の古い状態を返してしまうため、スカラーで読む。</p>
     */
    @Query("SELECT s.scheduleId FROM ShiftSlotEntity s WHERE s.id = :id")
    Optional<Long> findScheduleIdById(@Param("id") Long id);

    /** 枠を排他ロック付きで読む（最新のコミット済みの version・割当を読む。CMP-261010-1432 P）。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM ShiftSlotEntity s WHERE s.id = :id")
    Optional<ShiftSlotEntity> findByIdForUpdate(@Param("id") Long id);

    /** 親削除のみの連鎖。割当JSON・業務値・更新日時は保持する。 */
    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_slots s FORCE INDEX (idx_sslot_schedule_date)
            SET s.deleted_at = (SELECT sc.deleted_at FROM shift_schedules sc WHERE sc.id = :scheduleId),
                s.version = s.version + 1,
                s.updated_at = s.updated_at
            WHERE s.schedule_id = :scheduleId AND s.deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteByScheduleId(@Param("scheduleId") Long scheduleId);

    @Modifying(flushAutomatically = true)
    @Query(value = """
            UPDATE shift_slots
            SET deleted_at = UTC_TIMESTAMP(), version = version + 1, updated_at = updated_at
            WHERE id = :slotId AND deleted_at IS NULL
            """, nativeQuery = true)
    int softDeleteById(@Param("slotId") Long slotId);

    /**
     * スケジュールの全シフト枠を共有ロック付き（現在読み取り）で日付・開始時刻順に取得する。
     *
     * <p>割当の重なり判定（完全一致の二重割当の拒否）専用。MySQL の REPEATABLE READ では通常の SELECT は
     * トランザクション最初の読み取りで確定したスナップショットを返すため、親スケジュールのロック待機中に
     * 別操作がコミットした割当を見逃す。ロッキングリード（FOR SHARE）はスナップショットではなく最新のコミット済み
     * 状態を読むので、<b>親スケジュールを FOR UPDATE で取得した後</b>に呼ぶこと。親ロックで割当操作は直列化済みのため、
     * 書込ロックではなく共有ロックで足りる。</p>
     */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT s FROM ShiftSlotEntity s WHERE s.scheduleId = :scheduleId "
            + "ORDER BY s.slotDate ASC, s.startTime ASC, s.id ASC")
    List<ShiftSlotEntity> findByScheduleIdForShare(@Param("scheduleId") Long scheduleId);

    /**
     * スケジュールの全シフト枠を日付・開始時刻順で取得する。
     */
    List<ShiftSlotEntity> findByScheduleIdOrderBySlotDateAscStartTimeAsc(Long scheduleId);

    /**
     * スケジュールの生存枠の日付の最小値・最大値を返す（CMP-261115-1821）。枠が無ければ両方 null の 1 行。
     *
     * <p>公開の予算連動判定に使う候補の取得範囲を、公開 TX の外（認可の後）で決めるために使う。
     * 公開 TX は親ロックの後に枠を読み直し、この範囲から外れていれば再操作を促す。</p>
     */
    default com.mannschaft.app.shift.service.ShiftSlotDateRange findSlotDateRange(Long scheduleId) {
        // slotDate は @JdbcType(LocalDateJdbcType) で直接 JDBC DATE に固定しており、HQL の MIN/MAX は
        // この型を COMPARABLE と認めず起動時検証で落ちる。並べ替えの先頭・末尾で同じ範囲を取る。
        return findFirstByScheduleIdOrderBySlotDateAsc(scheduleId)
                .map(first -> new com.mannschaft.app.shift.service.ShiftSlotDateRange(
                        first.getSlotDate(),
                        findFirstByScheduleIdOrderBySlotDateDesc(scheduleId)
                                .map(ShiftSlotEntity::getSlotDate).orElse(first.getSlotDate())))
                .orElse(null);
    }

    java.util.Optional<ShiftSlotEntity> findFirstByScheduleIdOrderBySlotDateAsc(Long scheduleId);

    java.util.Optional<ShiftSlotEntity> findFirstByScheduleIdOrderBySlotDateDesc(Long scheduleId);

    /**
     * スケジュールの特定日のシフト枠を取得する。
     */
    List<ShiftSlotEntity> findByScheduleIdAndSlotDateOrderByStartTimeAsc(Long scheduleId, LocalDate slotDate);

    /**
     * ID一覧でシフト枠を一括取得する（N+1 防止用）。
     */
    List<ShiftSlotEntity> findAllByIdIn(Collection<Long> ids);

    /**
     * スケジュールのシフト枠数を取得する。
     */
    long countByScheduleId(Long scheduleId);

    /**
     * 指定ユーザーが割り当てられている全シフト枠を取得する（CMP-260908-2117）。
     *
     * <p><b>現在の割当状態の正本は {@code shift_slots.assigned_user_ids} である。</b>
     * 従来この経路は {@code shift_assignments.status = CONFIRMED} を引いており、
     * 同表に書き込むのが自動割当だけだったため、<b>手動割当したユーザーが
     * 「自分のシフト」に一切現れなかった</b>（本 CMP の本体）。</p>
     *
     * <p>可視性（未公開シフト表の遮断）は本クエリでは行わず、呼び出し側が
     * {@code ShiftScheduleVisibilityPolicy} で判定する。判定を SQL とポリシークラスの
     * 2 箇所に分散させないためである（削除済みスケジュールの枠だけは、
     * ネイティブクエリに {@code @SQLRestriction} が効かないので JOIN 側で落とす）。</p>
     *
     * <p>{@code JSON_CONTAINS(assigned_user_ids, CAST(:userId AS JSON))} は
     * 「JSON 配列が当該数値を要素として含むか」を判定する。列が {@code NULL} の場合
     * {@code JSON_CONTAINS} は {@code NULL} を返すため、割当なしの枠は自然に除外される。</p>
     *
     * @param userId 対象ユーザー ID
     * @return 当該ユーザーが割り当てられている枠（削除済みスケジュールの枠は除く）
     */
    @Query(value = "SELECT s.* FROM shift_slots s "
            + "JOIN shift_schedules sc ON sc.id = s.schedule_id "
            + "WHERE sc.deleted_at IS NULL "
            + "AND s.deleted_at IS NULL "
            + "AND JSON_CONTAINS(s.assigned_user_ids, CAST(:userId AS JSON))",
            nativeQuery = true)
    List<ShiftSlotEntity> findAllAssignedToUser(@Param("userId") Long userId);

    /**
     * 指定ユーザーの「今後の予定」用に、公開済みシフト表の割当枠を期間 {@code [fromDate, untilDate)}
     * で取得する（CMP-260908-2117。個人ダッシュボード {@code GET /api/v1/dashboard/upcoming-events}）。
     *
     * <p>従来は {@code ShiftAssignmentRepository#findUpcomingByUserIdBetween} を使っており、
     * 手動割当が現れなかった。割当の正本である JSON 列を引くよう置き換える。</p>
     *
     * <p><b>未公開シフト表の遮断</b>: 旧実装は {@code status = 'CONFIRMED'} が偶然の公開ガードに
     * なっていた（自動割当の確定は公開前後を問わないので、これは保証ですらなかった）。
     * JSON 参照へ移すと偶然のガードすら消えるため、{@link ShiftScheduleEntity#FULLY_VISIBLE_SQL} を
     * 明示条件として置く。MASKED（COLLECTING / ADJUSTING）も通さない。</p>
     *
     * <p>返却は枠エンティティそのもの（件数に関わらず 1 クエリ。N+1 回避）。
     * <b>スカラー列の投影（{@code Object[]}）にしない理由</b>: ネイティブクエリのスカラー投影は
     * JDBC 既定型で戻るため {@code DATE}/{@code TIME} 列が {@code java.sql.Date}/{@code java.sql.Time}
     * になり、呼び出し側の {@code (LocalDate)} キャストが実行時に落ちる。
     * エンティティで受ければ Hibernate の属性型変換が効く。
     * スケジュール名・チーム ID は呼び出し側が ID 一括取得で解決する（追加 1 クエリで定数本数）。</p>
     *
     * @param userId    対象ユーザー ID
     * @param fromDate  取得期間の開始日（含む）
     * @param untilDate 取得期間の終了日（含まない）
     */
    @Query(value = "SELECT s.* "
            + "FROM shift_slots s "
            + "JOIN shift_schedules sc ON sc.id = s.schedule_id "
            + "WHERE JSON_CONTAINS(s.assigned_user_ids, CAST(:userId AS JSON)) "
            + "AND s.deleted_at IS NULL "
            + "AND " + ShiftScheduleEntity.FULLY_VISIBLE_SQL + " "
            + "AND s.slot_date >= :fromDate AND s.slot_date < :untilDate "
            + "ORDER BY s.slot_date ASC, s.start_time ASC",
            nativeQuery = true)
    List<ShiftSlotEntity> findUpcomingAssignedByUserIdBetween(
            @Param("userId") Long userId,
            @Param("fromDate") LocalDate fromDate,
            @Param("untilDate") LocalDate untilDate);

    // ─────────────────────────────────────────────
    // CMP-261125-2115 既存の重なり割当の一回きり削除（ShiftOverlapAssignmentPurgeService）
    // ─────────────────────────────────────────────

    /**
     * 同じシフト表の中で、同じ人が時間の重なる枠に入っているシフト表の ID を返す（読み取りだけ）。
     *
     * <p>検出条件は Runbook の事前集計 SQL と同じ: 生きているシフト表・枠のみ、半開区間（端点が接するだけは
     * 重ならない）、日またぎは {@code ends_next_day}（または {@code end_time <= start_time}）で翌日まで延ばす。
     * 別のシフト表どうしは突き合わせない（マスター裁定 R1）。本クエリは走査の候補を絞るだけで、
     * 判定と削除は親ロックの後に Java（{@code ShiftAssignmentOverlapDetector}）で行う。</p>
     */
    @Query(value = """
            WITH au AS (
              SELECT s.id AS slot_id, s.schedule_id, jt.user_id,
                     TIMESTAMP(s.slot_date, s.start_time) AS st,
                     TIMESTAMP(s.slot_date, s.end_time)
                       + INTERVAL IF(s.ends_next_day OR s.end_time <= s.start_time, 1, 0) DAY AS en
              FROM shift_slots s
              JOIN shift_schedules sc ON sc.id = s.schedule_id AND sc.deleted_at IS NULL
              CROSS JOIN JSON_TABLE(s.assigned_user_ids, '$[*]' COLUMNS (user_id BIGINT UNSIGNED PATH '$')) jt
              WHERE s.deleted_at IS NULL AND JSON_TYPE(s.assigned_user_ids) = 'ARRAY')
            SELECT DISTINCT CAST(a.schedule_id AS SIGNED) AS schedule_id
            FROM au a JOIN au b
              ON a.schedule_id = b.schedule_id AND a.user_id = b.user_id
             AND a.slot_id < b.slot_id AND a.st < b.en AND b.st < a.en
            ORDER BY schedule_id
            """, nativeQuery = true)
    List<Long> findScheduleIdsWithOverlappingAssignments();

    /**
     * シフト表の生きている枠について、枠に入っている（slot, user）ごとの「割当時刻」を返す（陣立て書の割当時刻の規則）。
     *
     * <p>割当時刻 = 履歴 {@code shift_assignments} の REVOKED 以外・{@code deleted_at IS NULL} の行の最小時刻。
     * 行の時刻は {@code created_at}、ただし CONFIRMED 行は {@code updated_at} も考慮して遅い方を使う
     * （自動割当の確定行の {@code created_at} は提案の時刻で、確定の時刻は {@code updated_at} に残るため）。
     * 履歴が無ければ枠の {@code created_at} で代用する（CMP-260908-2117 より前の手動割当は履歴が無い）。</p>
     *
     * <p>比較は Java 側で文字列の辞書順で行う（同じ書式・同じ列基準なので、時刻の型変換やゾーン解釈に依らない）。
     * 親スケジュールを {@code FOR UPDATE} で取得した後に呼ぶこと。</p>
     */
    @Query(value = """
            SELECT CAST(s.id AS SIGNED) AS slotId,
                   CAST(jt.user_id AS SIGNED) AS userId,
                   DATE_FORMAT(COALESCE(
                       (SELECT MIN(IF(a.status = 'CONFIRMED', GREATEST(a.created_at, a.updated_at), a.created_at))
                          FROM shift_assignments a
                         WHERE a.slot_id = s.id AND a.user_id = jt.user_id
                           AND a.status <> 'REVOKED' AND a.deleted_at IS NULL),
                       s.created_at), '%Y-%m-%d %H.%i.%s.%f') AS assignmentSortKey
            FROM shift_slots s
            CROSS JOIN JSON_TABLE(s.assigned_user_ids, '$[*]' COLUMNS (user_id BIGINT UNSIGNED PATH '$')) jt
            WHERE s.schedule_id = :scheduleId AND s.deleted_at IS NULL
              AND JSON_TYPE(s.assigned_user_ids) = 'ARRAY'
            """, nativeQuery = true)
    List<AssignmentTimeRow> findAssignmentTimesByScheduleId(@Param("scheduleId") Long scheduleId);

    /** {@link #findAssignmentTimesByScheduleId(Long)} の射影。{@code assignmentSortKey} は割当時刻を辞書順で比較できる固定書式の文字列にした並べ替えキー（SQL へ束縛しない）。 */
    interface AssignmentTimeRow {
        Long getSlotId();

        Long getUserId();

        String getAssignmentSortKey();
    }
}
