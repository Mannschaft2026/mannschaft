package com.mannschaft.app.todo.repository;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.TodoEntity;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * TODOリポジトリ。
 */
public interface TodoRepository extends JpaRepository<TodoEntity, Long> {

    /**
     * IDで論理削除されていないTODOを取得する。
     */
    Optional<TodoEntity> findByIdAndDeletedAtIsNull(Long id);

    /** 保存用。共通scopeロックの後に最新の対象行を取り、削除・scope不一致を再確認する。 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT t FROM TodoEntity t WHERE t.id = :id AND t.deletedAt IS NULL")
    Optional<TodoEntity> findByIdForUpdate(@Param("id") Long id);

    /**
     * IDで論理削除済み（deleted_at IS NOT NULL）のTODOを取得する。
     *
     * <p>復元（restore）処理専用。通常の finder は deleted_at IS NULL のみを返すため、
     * 論理削除済み行を掘り起こすには本メソッドを使う。</p>
     */
    Optional<TodoEntity> findByIdAndDeletedAtIsNotNull(Long id);

    /**
     * スコープ別のTODO一覧を取得する（論理削除除外）。
     */
    Page<TodoEntity> findByScopeTypeAndScopeIdAndDeletedAtIsNull(
            TodoScopeType scopeType, Long scopeId, Pageable pageable);

    /**
     * スコープ別・ステータス別のTODO一覧を取得する（論理削除除外）。
     */
    Page<TodoEntity> findByScopeTypeAndScopeIdAndStatusAndDeletedAtIsNull(
            TodoScopeType scopeType, Long scopeId, TodoStatus status, Pageable pageable);

    /**
     * プロジェクト内のTODO一覧を取得する（論理削除除外）。
     */
    List<TodoEntity> findByProjectIdAndDeletedAtIsNullOrderBySortOrderAsc(Long projectId);

    /**
     * マイルストーン内のTODO数を取得する（論理削除除外）。
     */
    long countByMilestoneIdAndDeletedAtIsNull(Long milestoneId);

    /**
     * マイルストーン内の完了済みTODO数を取得する（論理削除除外）。
     */
    long countByMilestoneIdAndStatusAndDeletedAtIsNull(Long milestoneId, TodoStatus status);

    /**
     * プロジェクトに紐付かないTODOのうちプロジェクト内のもの（milestone_id = NULL）の数を取得する。
     */
    long countByProjectIdAndMilestoneIdIsNullAndDeletedAtIsNull(Long projectId);

    /**
     * プロジェクトに紐付かないTODOのうち完了済みの数を取得する。
     */
    long countByProjectIdAndMilestoneIdIsNullAndStatusAndDeletedAtIsNull(Long projectId, TodoStatus status);

    /**
     * 複数IDで論理削除されていないTODOを取得する（一括ステータス変更用）。
     */
    List<TodoEntity> findByIdInAndDeletedAtIsNull(List<Long> ids);

    /**
     * ユーザーに割り当てられた全TODOを取得する（全スコープ横断）。
     *
     * <p>取り消し済み（{@code CANCELLED}）は返さない（CMP-261202-1548 ALZ-1）。CANCELLED はシフト側の都合
     * （割当解除の後始末・シフト表のアーカイブ）でシステムが付ける状態で、ステータスラベルのバケットにも FE の
     * ステータス選択にも無いため、利用者がマイ TODO で扱う対象ではない。ダッシュボード（{@code OPEN}/
     * {@code IN_PROGRESS} に絞る）・マイカレンダー（{@link #findMyCalendarTodos}）が取り消し済みを出さないのとそろえる。
     * 完了済み（{@code COMPLETED}）は従来どおり返す。</p>
     */
    @Query("""
            SELECT t FROM TodoEntity t
            WHERE t.deletedAt IS NULL
              AND t.status <> com.mannschaft.app.todo.TodoStatus.CANCELLED
              AND t.id IN (SELECT ta.todoId FROM TodoAssigneeEntity ta WHERE ta.userId = :userId)
            ORDER BY t.dueDate ASC NULLS LAST, t.priority DESC
            """)
    List<TodoEntity> findMyTodos(@Param("userId") Long userId);

    /**
     * マイカレンダー用: 本人担当・未完了・期限ありで指定期間と交差する TODO を全スコープから取得する。
     *
     * <p>{@code todo_assignees.user_id} の索引で担当者を絞り、TODO 本体は主キーで参照する。
     * EXISTS を用いるため、共同担当の同一 TODO を重複して返さない。</p>
     */
    @Query("""
            SELECT t FROM TodoEntity t
            WHERE t.deletedAt IS NULL
              AND t.dueDate IS NOT NULL
              AND t.dueDate >= :fromDate
              AND COALESCE(t.startDate, t.dueDate) <= :toDate
              AND t.status IN (com.mannschaft.app.todo.TodoStatus.OPEN,
                               com.mannschaft.app.todo.TodoStatus.IN_PROGRESS)
              AND EXISTS (
                  SELECT 1 FROM TodoAssigneeEntity ta
                  WHERE ta.todoId = t.id AND ta.userId = :userId
              )
            ORDER BY COALESCE(t.startDate, t.dueDate) ASC, t.dueDate ASC, t.id ASC
            """)
    List<TodoEntity> findMyCalendarTodos(
            @Param("userId") Long userId,
            @Param("fromDate") LocalDate fromDate,
            @Param("toDate") LocalDate toDate);

    /**
     * 統合インボックス（TODO_DUE）に出す TODO の条件: 本人担当・未完了・期限が {@code :cutoff} 以前（期限切れを含む）・
     * いま見られるスコープ。全件の判定（{@link #findMyDueTodoRows}）と表示分の中身（{@link #findMyDueTodoContents}）で
     * 同じ文字列を使い、条件がずれないようにする。{@code :teamIds}・{@code :organizationIds} は空にしないこと。
     */
    String MY_DUE_TODO_WHERE = """
            WHERE t.deletedAt IS NULL
              AND t.dueDate IS NOT NULL
              AND t.dueDate <= :cutoff
              AND t.status IN (com.mannschaft.app.todo.TodoStatus.OPEN,
                               com.mannschaft.app.todo.TodoStatus.IN_PROGRESS)
              AND t.id IN (SELECT ta.todoId FROM TodoAssigneeEntity ta WHERE ta.userId = :userId)
              AND ((t.scopeType = com.mannschaft.app.todo.TodoScopeType.PERSONAL AND t.scopeId = :userId)
                OR (t.scopeType = com.mannschaft.app.todo.TodoScopeType.TEAM AND t.scopeId IN :teamIds)
                OR (t.scopeType = com.mannschaft.app.todo.TodoScopeType.ORGANIZATION
                    AND t.scopeId IN :organizationIds))
            """;

    /** 受信箱の判定用の行（題名・説明は読まない）。 */
    interface DueTodoRow {
        Long getId();

        LocalDate getDueDate();

        LocalTime getDueTime();

        TodoScopeType getScopeType();

        Long getScopeId();
    }

    /** 受信箱に表示する中身。 */
    interface DueTodoContent {
        Long getId();

        String getTitle();

        String getDescription();
    }

    /**
     * 受信箱の 1 段目: 条件に合う TODO の判定用の行を、期限の早い順（＝緊急度の高い順）に最大 {@code limit} 件返す
     * （CMP-270101-0901）。
     *
     * @param cutoff 近接上限日（ユーザーの暦日で {@code today + NEAR_DAYS}）
     */
    @Query("""
            SELECT t.id AS id, t.dueDate AS dueDate, t.dueTime AS dueTime, t.scopeType AS scopeType,
                   t.scopeId AS scopeId
            FROM TodoEntity t
            """ + MY_DUE_TODO_WHERE + " ORDER BY t.dueDate ASC, t.id ASC")
    List<DueTodoRow> findMyDueTodoRows(
            @Param("userId") Long userId, @Param("cutoff") LocalDate cutoff,
            @Param("teamIds") Collection<Long> teamIds,
            @Param("organizationIds") Collection<Long> organizationIds, Limit limit);

    /** 受信箱の 2 段目: 指定した TODO のうち、いまも条件に合うものの題名・説明（CMP-270101-0901）。 */
    @Query("SELECT t.id AS id, t.title AS title, t.description AS description FROM TodoEntity t "
            + MY_DUE_TODO_WHERE + " AND t.id IN :ids")
    List<DueTodoContent> findMyDueTodoContents(
            @Param("userId") Long userId, @Param("cutoff") LocalDate cutoff,
            @Param("teamIds") Collection<Long> teamIds,
            @Param("organizationIds") Collection<Long> organizationIds, @Param("ids") Collection<Long> ids);

    /** 担当している TODO のスコープ。 */
    interface ScopeRef {
        TodoScopeType getScopeType();

        Long getScopeId();
    }

    /**
     * 担当している未削除の TODO のスコープを重複なしで返す。担当の行は脱退しても残るので、
     * 呼び出し側（{@code TodoAccessGuard#findViewableAssignedScopes}）がいまの所属で絞る。
     */
    @Query("""
            SELECT DISTINCT t.scopeType AS scopeType, t.scopeId AS scopeId FROM TodoEntity t
            WHERE t.deletedAt IS NULL
              AND t.id IN (SELECT ta.todoId FROM TodoAssigneeEntity ta WHERE ta.userId = :userId)
            """)
    List<ScopeRef> findAssignedScopes(@Param("userId") Long userId);

    /**
     * 子TODO一覧を取得する（sortOrder昇順、論理削除除外）。
     */
    List<TodoEntity> findByParentIdAndDeletedAtIsNullOrderBySortOrderAsc(Long parentId);

    /**
     * 直接の子TODO件数を取得する（論理削除除外）。
     */
    long countByParentIdAndDeletedAtIsNull(Long parentId);

    /**
     * 子孫TODO合計件数を取得する（2階層分、論理削除除外）。
     */
    @Query("""
            SELECT COUNT(t) FROM TodoEntity t
            WHERE t.deletedAt IS NULL
              AND (t.parentId = :parentId
                   OR t.parentId IN (
                       SELECT c.id FROM TodoEntity c
                       WHERE c.parentId = :parentId AND c.deletedAt IS NULL))
            """)
    long countDescendants(@Param("parentId") Long parentId);

    /**
     * 子孫TODO完了件数を取得する（2階層分、論理削除除外）。
     */
    @Query("""
            SELECT COUNT(t) FROM TodoEntity t
            WHERE t.deletedAt IS NULL
              AND t.status = com.mannschaft.app.todo.TodoStatus.COMPLETED
              AND (t.parentId = :parentId
                   OR t.parentId IN (
                       SELECT c.id FROM TodoEntity c
                       WHERE c.parentId = :parentId AND c.deletedAt IS NULL))
            """)
    long countCompletedDescendants(@Param("parentId") Long parentId);

    /**
     * ルートTODOのみ（親なし）のページネーション取得（論理削除除外）。
     */
    Page<TodoEntity> findByScopeTypeAndScopeIdAndDeletedAtIsNullAndParentIdIsNull(
            TodoScopeType scopeType, Long scopeId, Pageable pageable);

    /**
     * ルートTODOのみ（親なし）ステータスフィルタ付きページネーション取得（論理削除除外）。
     */
    Page<TodoEntity> findByScopeTypeAndScopeIdAndStatusAndDeletedAtIsNullAndParentIdIsNull(
            TodoScopeType scopeType, Long scopeId, TodoStatus status, Pageable pageable);

    /**
     * ガントバー用: start_date・due_date の両方が非NULLで期間が交差するTODOを取得する（論理削除除外）。
     */
    @Query("""
            SELECT t FROM TodoEntity t
            WHERE t.scopeType = :scopeType
              AND t.scopeId = :scopeId
              AND t.startDate IS NOT NULL
              AND t.dueDate IS NOT NULL
              AND t.startDate <= :toDate
              AND t.dueDate >= :fromDate
              AND t.deletedAt IS NULL
            ORDER BY t.startDate ASC, t.id ASC
            """)
    List<TodoEntity> findGanttTodos(
            @Param("scopeType") TodoScopeType scopeType,
            @Param("scopeId") Long scopeId,
            @Param("fromDate") LocalDate fromDate,
            @Param("toDate") LocalDate toDate
    );

    /**
     * 進捗按分用: 直接の子TODOをID昇順で取得する（論理削除除外）。
     */
    List<TodoEntity> findByParentIdAndDeletedAtIsNullOrderByIdAsc(Long parentId);

    /**
     * linked_schedule_idによるTODO検索（連携解除・存在確認用）。論理削除除外。
     */
    Optional<TodoEntity> findByLinkedScheduleIdAndDeletedAtIsNull(Long linkedScheduleId);

    /**
     * マイルストーン内のTODO一覧を取得する（論理削除除外、F02.7 ゲート連携用）。
     */
    List<TodoEntity> findByMilestoneIdAndDeletedAtIsNull(Long milestoneId);

    /**
     * マイルストーン内のロック中 TODO 数を取得する（F02.7 ゲートサマリー用、論理削除除外）。
     */
    long countByMilestoneIdAndMilestoneLockedTrueAndDeletedAtIsNull(Long milestoneId);

    /**
     * 明日期限の未完了かつ非ロック TODO を取得する（F04.3 期限リマインダーバッチ実装用）。
     *
     * <p>F02.7 設計書 §5.2「ロック中 TODO への通知抑制」に基づき
     * {@code milestone_locked = FALSE} を条件に含める。これによりロック中タスクに対する
     * {@code TODO_DUE_TOMORROW} / {@code TODO_OVERDUE} 通知を抑制する。</p>
     *
     * <p>F04.3 期限リマインダーバッチ本体は別 Phase で実装。本クエリは実装時にそのまま
     * 使用できるよう先行提供する。</p>
     *
     * @param dueDate 対象日（明日）
     * @return 明日期限かつ未完了・非ロックの TODO 一覧
     */
    @Query("""
            SELECT t FROM TodoEntity t
            WHERE t.deletedAt IS NULL
              AND t.dueDate = :dueDate
              AND t.status IN (com.mannschaft.app.todo.TodoStatus.OPEN,
                               com.mannschaft.app.todo.TodoStatus.IN_PROGRESS)
              AND t.milestoneLocked = false
            ORDER BY t.id ASC
            """)
    List<TodoEntity> findDueTomorrowForReminder(@Param("dueDate") LocalDate dueDate);

    /**
     * 期限超過の未完了かつ非ロック TODO を取得する（F04.3 期限リマインダーバッチ実装用）。
     *
     * <p>F02.7 設計書 §5.2 に基づき {@code milestone_locked = FALSE} を条件に含める。</p>
     *
     * <p>CMP-261202-1548（検分 中1）: シフト枠連動の ToDo（{@code linked_shift_slot_id IS NOT NULL}）は対象にしない。
     * シフト ToDo は勤務終了で自動完了する設計（F03.5 マスター裁定 R1）で、期限超過を出し続けないための裁定である。
     * {@code due_date} は勤務日なので、日跨ぎ枠は翌朝まだ勤務中でも超過に見え、シフト機能の停止中（自動完了が止まる）にも
     * 届いていた。明日期限の事前通知（{@link #findDueTomorrowForReminder}）はシフト ToDo も対象のまま。</p>
     *
     * @param today 今日の日付（due_date &lt; today を超過とみなす）
     * @return 期限超過かつ未完了・非ロックの TODO 一覧（シフト ToDo を除く）
     */
    @Query("""
            SELECT t FROM TodoEntity t
            WHERE t.deletedAt IS NULL
              AND t.dueDate < :today
              AND t.status IN (com.mannschaft.app.todo.TodoStatus.OPEN,
                               com.mannschaft.app.todo.TodoStatus.IN_PROGRESS)
              AND t.milestoneLocked = false
              AND t.linkedShiftSlotId IS NULL
            ORDER BY t.dueDate ASC, t.id ASC
            """)
    List<TodoEntity> findOverdueForReminder(@Param("today") LocalDate today);

    /**
     * 指定シフト表がいまも ARCHIVED のときだけ、そのシフト表の枠に紐づく未完了（OPEN または IN_PROGRESS）・未削除の
     * シフト ToDo を取得し、ロックする。Phase 4-γ: ARCHIVED 遷移時の自動キャンセル用
     * （{@code ShiftScheduleTodoArchiveService}）。
     *
     * <p>CMP-261202-1521: ToDo はシフト表の ID を持たないため、枠 {@code shift_slots.schedule_id} を JOIN して絞る
     * （{@code linked_schedule_id} は予定 {@code schedules} 連携専用）。論理削除済みの枠の ToDo も取り消す対象なので、
     * 枠の {@code deleted_at} は見ない。</p>
     *
     * <p>CMP-261203-1211: シフト表 {@code shift_schedules} も JOIN し、{@code s.status = 'ARCHIVED'} で絞る。取消は
     * AFTER_COMMIT の非同期リスナーで走るため、アーカイブの直後にアーカイブ解除（ARCHIVED → PUBLISHED）がコミットされると、
     * 解除の後に取消が走りうる。ロックの付いた読み取りは最新のコミット済みの行を読むので、解除が先にコミットされていれば
     * 0 件で何もしない。</p>
     * <ul>
     *   <li>{@code FOR SHARE OF s}: シフト表の行を共有ロックし、取消の TX がコミットするまでアーカイブ解除（行の更新）を
     *       待たせる（解除が取消の途中に割り込まない）</li>
     *   <li>{@code FOR UPDATE OF t}: 取り消す ToDo の行を排他ロックする。共有ロックのまま保存すると、同じシフト表の取消が
     *       2 本重なったときに S → X の昇格で互いを待つデッドロックになりうるため</li>
     * </ul>
     *
     * <p><b>ドメイン越境について</b>: ToDo はシフト表の ID を持たず枠 ID だけを持つため、shift ドメインの
     * {@code shift_slots}・{@code shift_schedules} を読み取りで JOIN する（書き込みは自ドメインの TODO だけ）。</p>
     *
     * @param scheduleId 対象シフトスケジュールID
     * @return 取り消す対象の TODO 一覧（シフト表が ARCHIVED でなければ空）
     */
    @Query(value = """
            SELECT t.* FROM todos t
            INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id
            INNER JOIN shift_schedules s ON s.id = sl.schedule_id
            WHERE sl.schedule_id = :scheduleId
              AND s.status = 'ARCHIVED'
              AND t.status IN ('OPEN', 'IN_PROGRESS')
              AND t.deleted_at IS NULL
            ORDER BY t.id
            FOR UPDATE OF t
            FOR SHARE OF s
            """, nativeQuery = true)
    List<TodoEntity> lockOpenShiftLinkedTodosOfArchivedSchedule(@Param("scheduleId") Long scheduleId);

    /**
     * CMP-261202-1521: 指定の枠・担当者のうち、枠連動の個人 TODO が既に在る組（slot_id, user_id）を返す。
     * 取消済み・論理削除済みも含める（UNIQUE の対象であり、取り消した ToDo を作り直さないため）。
     */
    @Query("""
            SELECT t.linkedShiftSlotId, t.scopeId FROM TodoEntity t
            WHERE t.scopeType = com.mannschaft.app.todo.TodoScopeType.PERSONAL
              AND t.linkedShiftSlotId IN :slotIds
              AND t.scopeId IN :userIds
            """)
    List<Object[]> findExistingShiftSlotPersonalPairs(
            @Param("slotIds") java.util.Collection<Long> slotIds,
            @Param("userIds") java.util.Collection<Long> userIds);

    /**
     * CMP-261202-1521: 枠が生存で、その人がまだ割り当てられていて、シフト表が生存かつ ARCHIVED でないときだけ
     * 枠 ID を返し、枠とシフト表の行を共有ロック（{@code FOR SHARE}）する。
     *
     * <ul>
     *   <li>シフト表の共有ロック: 公開と ARCHIVED の競合で OPEN の ToDo を残さないため（ARCHIVED への遷移はこの TX の
     *       コミットを待つ）</li>
     *   <li>枠の共有ロック＋{@code JSON_CONTAINS}: 取消側（{@link #lockOpenPersonalShiftSlotTodosOfUnassignedUsers}）と対称。
     *       作成の直前に割当から外された人の ToDo を作らない（割当解除はこの TX のコミットを待つ）。割当 JSON の要素は
     *       数値・文字列のどちらでも読む</li>
     * </ul>
     *
     * <p>勤務の終了時刻はここでは見ない（ロックの目的はシフト表の状態と割当の継続の確認）。終わった枠の判定は
     * {@code ShiftSlotTodoCreateService#hasEnded} が Hibernate を通した {@code LocalTime} で行う。生 SQL で
     * {@code end_time} と JST の現在時刻を比べてはならない（{@code hibernate.jdbc.time_zone=UTC} のため、Entity 経由で
     * 保存した生の列値は 9 時間前にずれている）。</p>
     *
     * <p><b>ドメイン越境について</b>: 状態の確認だけのため shift ドメインの表を読み取りで JOIN する。</p>
     *
     * @param slotId  シフト枠ID
     * @param userId  担当者のユーザーID
     */
    @Query(value = """
            SELECT sl.id FROM shift_slots sl
            INNER JOIN shift_schedules s ON s.id = sl.schedule_id
            WHERE sl.id = :slotId AND sl.deleted_at IS NULL
              AND s.deleted_at IS NULL AND s.status <> 'ARCHIVED'
              AND (COALESCE(JSON_CONTAINS(sl.assigned_user_ids, CAST(:userId AS JSON)), 0) = 1
                   OR COALESCE(JSON_CONTAINS(sl.assigned_user_ids, JSON_QUOTE(CAST(:userId AS CHAR))), 0) = 1)
            FOR SHARE OF sl, s
            """, nativeQuery = true)
    List<Long> lockAssignedLiveSlotOfNonArchivedSchedule(@Param("slotId") Long slotId, @Param("userId") Long userId);

    /**
     * CMP-261202-1521: 整合バッチ用。公開済み（PUBLISHED）・生存シフト表の生存枠の担当者で、枠連動の個人 TODO が
     * 無い（取消済み・論理削除済みも「在る」扱い）組を返す。
     *
     * <p>列: slot_id, user_id, slot_date, start_time, end_time, ends_next_day, created_by（公開者。無ければ作成者）。
     * 割当 JSON の要素は数値・文字列のどちらでも読む（{@code JSON_TABLE}。数値でない要素は除く）。</p>
     *
     * <p><b>ドメイン越境について</b>: 作り漏れの検出は shift の割当と ToDo のズレそのものを見る処理なので、
     * shift ドメインの表を読み取りで JOIN する。</p>
     *
     * <p>勤務日が {@code fromDate} 以降の枠だけを返す（日付だけの粗い絞り込み。{@code slot_date} は DATE なので JDBC の
     * ゾーン変換でずれない）。終わった勤務枠の精密な除外は呼び出し側（{@code ShiftSlotTodoCreateService#hasEnded}）が、
     * Hibernate を通して得た時刻で行う。生 SQL で {@code end_time} と JST の現在時刻を比べてはならない
     * （{@code hibernate.jdbc.time_zone=UTC} のため、Entity 経由で保存した生の列値は 9 時間前にずれている）。
     * 勤務日の新しい順に返し、粗い絞り込みに残る終わった枠（前日・当日）で上限が埋まりにくくする。</p>
     *
     * @param limit    1 回の上限（残りは次回が拾う。冪等）
     * @param fromDate 勤務日の下限（JST の今日の前日。日跨ぎ枠を拾うため）
     */
    @Query(value = """
            SELECT sl.id, jt.user_id, sl.slot_date, sl.start_time, sl.end_time, sl.ends_next_day,
                   COALESCE(s.published_by, s.created_by) AS created_by
            FROM shift_slots sl
            INNER JOIN shift_schedules s ON s.id = sl.schedule_id
              AND s.deleted_at IS NULL AND s.status = 'PUBLISHED'
            INNER JOIN JSON_TABLE(sl.assigned_user_ids, '$[*]'
                COLUMNS (user_id BIGINT PATH '$' NULL ON ERROR NULL ON EMPTY)) jt
            WHERE sl.deleted_at IS NULL
              AND jt.user_id IS NOT NULL
              AND sl.slot_date >= :fromDate
              AND NOT EXISTS (
                SELECT 1 FROM todos t
                WHERE t.linked_shift_slot_id = sl.id
                  AND t.scope_type = 'PERSONAL'
                  AND t.scope_id = jt.user_id)
            ORDER BY sl.slot_date DESC, sl.id, jt.user_id
            LIMIT :limit
            """, nativeQuery = true)
    List<Object[]> findMissingShiftSlotPersonalTodos(@Param("limit") int limit, @Param("fromDate") LocalDate fromDate);

    /**
     * 指定の枠に紐づく、指定ユーザーの個人 TODO のうち未完了（OPEN / IN_PROGRESS）のものを取得する。
     *
     * <p>CMP-261125-2115: シフト枠から割当を外された人の、公開時に自動作成された個人 TODO を取り消すために使う。
     * 完了済み・取消済み・論理削除済みは含めない。</p>
     *
     * @param slotId  シフト枠ID（{@code linked_shift_slot_id}）
     * @param userIds 割当を外されたユーザーID（個人 TODO の {@code scope_id}）
     */
    @Query("""
            SELECT t FROM TodoEntity t
            WHERE t.linkedShiftSlotId = :slotId
              AND t.scopeType = com.mannschaft.app.todo.TodoScopeType.PERSONAL
              AND t.scopeId IN :userIds
              AND t.status IN (com.mannschaft.app.todo.TodoStatus.OPEN,
                               com.mannschaft.app.todo.TodoStatus.IN_PROGRESS)
              AND t.deletedAt IS NULL
            """)
    List<TodoEntity> findOpenPersonalShiftSlotTodos(
            @Param("slotId") Long slotId, @Param("userIds") java.util.Collection<Long> userIds);

    /**
     * CMP-261125-2115 検分差し戻し（重大 1）: 担当していない人の、枠に紐づいた未完了（OPEN / IN_PROGRESS）の個人 TODO を、
     * 行ロックを取って取得する（整合バッチ用。取りこぼしの最終的な受け皿）。
     *
     * <ul>
     *   <li>対象はシフト公開時に自動作成された個人 TODO（{@code linked_shift_slot_id}・{@code scope_type=PERSONAL}・
     *       {@code scope_id} が本人）で、本人が<b>いまの割当 JSON にいない</b>もの</li>
     *   <li>枠は生存しているもの、シフト表は生存していて ARCHIVED でないものだけ（ARCHIVED は
     *       {@code ShiftScheduleTodoArchiveService} が扱う）</li>
     *   <li>割当 JSON の要素は数値・文字列のどちらでも「いる」と判定する（安全側）</li>
     *   <li>{@code FOR UPDATE OF t, sl}: ToDo と枠の行をロックする。実行時の割当操作は枠の行を更新するので、
     *       検出と取消の間に同じ人が戻されることはない（戻す操作はこの TX のコミットを待ち、待ったときはこちらが
     *       最新の割当 JSON を読む）。シフト表の行はロックしない（割当操作の「親 → 枠」の順と循環しない）</li>
     * </ul>
     *
     * <p><b>ドメイン越境について</b>: 整合検出は ToDo と割当のズレそのものを見る処理なので、shift ドメインの表を
     * JOIN する（書き込みは自ドメインの TODO だけ）。</p>
     *
     * @param limit 1 回の上限（残りは次回が拾う。冪等）
     */
    @Query(value = """
            SELECT t.* FROM todos t
            INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id AND sl.deleted_at IS NULL
            INNER JOIN shift_schedules s ON s.id = sl.schedule_id
              AND s.deleted_at IS NULL AND s.status <> 'ARCHIVED'
            WHERE t.linked_shift_slot_id IS NOT NULL
              AND t.scope_type = 'PERSONAL'
              AND t.status IN ('OPEN', 'IN_PROGRESS')
              AND t.deleted_at IS NULL
              AND COALESCE(JSON_CONTAINS(sl.assigned_user_ids, CAST(t.scope_id AS JSON)), 0) = 0
              AND COALESCE(JSON_CONTAINS(sl.assigned_user_ids, JSON_QUOTE(CAST(t.scope_id AS CHAR))), 0) = 0
            ORDER BY t.id
            LIMIT :limit
            FOR UPDATE OF t, sl
            """, nativeQuery = true)
    List<TodoEntity> lockOpenPersonalShiftSlotTodosOfUnassignedUsers(@Param("limit") int limit);

    /**
     * CMP-261202-1548: 自動完了バッチ用。勤務日が {@code toDate} 以前の、枠連動の個人 TODO のうち未完了
     * （OPEN / IN_PROGRESS）・論理削除されていないものを、ID の昇順（{@code id > afterId}）で返す。
     *
     * <p>列: todo_id, slot_date, end_time, ends_next_day。<b>終了の判定は SQL でしない</b>（{@code hibernate.jdbc.time_zone=UTC}
     * のため生の {@code end_time} は 9 時間ずれる）。SQL は勤務日（DATE・ずれない）の粗い絞り込みと状態・削除の条件だけで、
     * 精密な判定は呼び出し側が {@code ShiftSlotWorkTime#hasEnded}（Hibernate 経由の {@code LocalTime}）で行う。</p>
     *
     * <p><b>ドメイン越境について</b>: 勤務の終了時刻は shift の枠にあるので、shift_slots を読み取りだけで JOIN する
     * （書き込みは自ドメインの TODO のみ）。</p>
     *
     * <p>索引 {@code idx_todos_status_shift_slot (status, linked_shift_slot_id)}（V279）で、未完了のシフト ToDo だけを
     * 範囲で読む（完了済みのシフト ToDo・シフト以外の ToDo を走査しない）。日付の下限は付けない（機能停止中の追いつき）。</p>
     */
    @Query(value = """
            SELECT t.id, sl.slot_date, sl.end_time, sl.ends_next_day
            FROM todos t
            INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id
            WHERE t.id > :afterId
              AND t.linked_shift_slot_id IS NOT NULL
              AND t.scope_type = 'PERSONAL'
              AND t.deleted_at IS NULL
              AND t.status IN ('OPEN', 'IN_PROGRESS')
              AND sl.slot_date <= :toDate
            ORDER BY t.id
            LIMIT :limit
            """, nativeQuery = true)
    List<Object[]> findShiftSlotTodoCompletionCandidates(@Param("afterId") long afterId,
                                                         @Param("toDate") LocalDate toDate,
                                                         @Param("limit") int limit);

    /**
     * CMP-261202-1548（検分 軽微1）: 自動完了バッチ用。シフト ToDo を、いまも未完了（OPEN / IN_PROGRESS）・未削除の
     * ときだけ COMPLETED にする条件付き UPDATE。{@code completed_by} は NULL（システムによる完了）。
     *
     * <p>{@link TodoEntity} に {@code @Version} が無いため、読んでから {@code save} すると、その間に本人が取り消した・
     * 編集した内容を読んだ時点の値で書き戻してしまう（lost update）。条件付き UPDATE は行ロックを取ってから最新の行で
     * 条件を評価するので、本人の操作が先にコミットされていれば 0 件で何も変えない。{@code updated_at} は
     * {@code @PreUpdate} の代わりに呼び出し側の時刻で更新する（一括 UPDATE ではエンティティのコールバックが走らない）。
     * 時刻はパラメータで渡し、Entity 経由の保存と同じ格納基準（{@code hibernate.jdbc.time_zone}）で書く。</p>
     *
     * <p>CMP-261203-1211: COMPLETED へ移すので、{@link TodoEntity#changeStatus(TodoStatus, Long)} と同じくシステム取消の理由
     * （{@code cancel_reason}）を NULL にする（対象は未完了なので通常は元から NULL。不変条件を一括 UPDATE でも崩さないため）。
     * ステータスラベルも同じ理由で外す（未完了の TODO に付いたラベルは COMPLETED と食い違う。F02.3.1 §5.1）。</p>
     *
     * @return 更新した件数（0 または 1）
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            UPDATE TodoEntity t
            SET t.status = com.mannschaft.app.todo.TodoStatus.COMPLETED,
                t.cancelReason = NULL,
                t.statusLabelId = NULL,
                t.completedAt = :now,
                t.completedBy = NULL,
                t.updatedAt = :now
            WHERE t.id = :id
              AND t.linkedShiftSlotId IS NOT NULL
              AND t.status IN (com.mannschaft.app.todo.TodoStatus.OPEN,
                               com.mannschaft.app.todo.TodoStatus.IN_PROGRESS)
              AND t.deletedAt IS NULL
            """)
    int completeShiftSlotTodoIfOpen(@Param("id") long id, @Param("now") java.time.LocalDateTime now);

    // ─────────────────────────────────────────────────────────────
    // CMP-261203-1211 PR-2: シフト表のアーカイブ解除による ToDo の再開
    // ─────────────────────────────────────────────────────────────

    /**
     * アーカイブ解除で再開する ToDo の述語（FROM 以降。実行時のロック付き取得 {@link #lockReopenableTodosOfPublishedSchedule}
     * と、影響件数の照会 {@link #findReopenableTodoRowsOfSchedule} が<b>同じ文字列</b>を使う。述語を二重に書かない）。
     *
     * <ul>
     *   <li>アーカイブが取り消したもの: {@code CANCELLED} かつ {@code cancel_reason = 'SHIFT_ARCHIVED'}・未削除。
     *       本人の取消・割当解除の取消（SHIFT_UNASSIGNED）・列の追加前の取消済み（理由 NULL）は含めない</li>
     *   <li>個人 ToDo（{@code scope_type = 'PERSONAL'}）で、{@code scope_id}（本人）が<b>いまの割当 JSON にいる</b>。
     *       割当 JSON の要素は数値・文字列のどちらでも「いる」と判定する（{@link #lockOpenPersonalShiftSlotTodosOfUnassignedUsers} と同じ）</li>
     *   <li>枠・シフト表は生存しているもの（論理削除済みの枠の ToDo は戻さない）</li>
     * </ul>
     *
     * <p>勤務が終わった枠かどうかはここでは見ない（{@code hibernate.jdbc.time_zone=UTC} のため、生の {@code end_time} を JST の
     * 現在時刻と比べると 9 時間ずれる）。{@code slot_date} / {@code end_time} / {@code ends_next_day} を返し、呼び出し側が
     * {@code ShiftSlotWorkTime#hasEnded}（Hibernate 経由の {@code LocalTime}）で判定する。</p>
     */
    String REOPENABLE_TODO_FROM_WHERE = """
            FROM todos t
            INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id AND sl.deleted_at IS NULL
            INNER JOIN shift_schedules s ON s.id = sl.schedule_id AND s.deleted_at IS NULL
            WHERE (:scheduleId IS NULL OR sl.schedule_id = :scheduleId)
              AND t.status = 'CANCELLED'
              AND t.cancel_reason = 'SHIFT_ARCHIVED'
              AND t.scope_type = 'PERSONAL'
              AND t.deleted_at IS NULL
              AND (COALESCE(JSON_CONTAINS(sl.assigned_user_ids, CAST(t.scope_id AS JSON)), 0) = 1
                   OR COALESCE(JSON_CONTAINS(sl.assigned_user_ids, JSON_QUOTE(CAST(t.scope_id AS CHAR))), 0) = 1)
            """;

    /**
     * アーカイブ解除で再開する候補の ToDo を、シフト表が<b>いまも PUBLISHED のときだけ</b>、ロックを取って返す。
     * 列: todo_id, slot_date, end_time, ends_next_day（終了判定は呼び出し側）。
     *
     * <p>{@link #lockOpenShiftLinkedTodosOfArchivedSchedule} と対称: 再開は AFTER_COMMIT の非同期リスナーで走るため、解除の直後に
     * 再アーカイブがコミットされると、アーカイブの後で再開してしまいうる。ロック付きの読み取りは最新のコミット済みの行を読むので、
     * 再アーカイブが先ならシフト表は PUBLISHED でなく 0 件。{@code FOR SHARE OF s, sl} は再アーカイブ・割当の変更を、この TX の
     * コミットまで待たせる。{@code FOR UPDATE OF t} は ToDo の行を排他ロックする（S → X の昇格によるデッドロックを避ける）。</p>
     */
    @Query(value = "SELECT t.id, sl.slot_date, sl.end_time, sl.ends_next_day " + REOPENABLE_TODO_FROM_WHERE + """
              AND s.status = 'PUBLISHED'
            ORDER BY t.id
            FOR UPDATE OF t
            FOR SHARE OF s, sl
            """, nativeQuery = true)
    List<Object[]> lockReopenableTodosOfPublishedSchedule(@Param("scheduleId") Long scheduleId);

    /**
     * 影響件数の照会用: シフト表の状態を問わず（照会時点では ARCHIVED）、解除すれば再開される候補を返す（ロックなし）。
     * 述語は {@link #REOPENABLE_TODO_FROM_WHERE} で実行時と同じ。列は {@link #lockReopenableTodosOfPublishedSchedule} と同じ。
     */
    @Query(value = "SELECT t.id, sl.slot_date, sl.end_time, sl.ends_next_day " + REOPENABLE_TODO_FROM_WHERE
            + " ORDER BY t.id", nativeQuery = true)
    List<Object[]> findReopenableTodoRowsOfSchedule(@Param("scheduleId") Long scheduleId);

    /**
     * 整合バッチ用（取りこぼしの受け皿）: いまも PUBLISHED なのに、アーカイブで取り消された ToDo が再開候補のまま残っている
     * シフト表の ID を返す。述語は {@link #REOPENABLE_TODO_FROM_WHERE}（{@code scheduleId = NULL} で全シフト表）で、
     * 実行時の再開と同じ。
     *
     * <p>{@code fromDate} 以降の勤務日の枠だけを見る（DATE の粗い絞り込み。終わった枠の ToDo は戻らないので、候補に残り続けて
     * 上限を埋めないようにする。精密な終了判定は再開側が行う）。</p>
     *
     * @param fromDate 勤務日の下限（JST の今日の前日。日跨ぎ枠を拾うため）
     * @param limit    1 回の上限（残りは次回が拾う。冪等）
     */
    @Query(value = "SELECT DISTINCT sl.schedule_id " + REOPENABLE_TODO_FROM_WHERE + """
              AND s.status = 'PUBLISHED'
              AND sl.slot_date >= :fromDate
            ORDER BY sl.schedule_id
            LIMIT :limit
            """, nativeQuery = true)
    List<Long> findPublishedScheduleIdsWithReopenableTodos(@Param("scheduleId") Long scheduleId,
                                                           @Param("fromDate") LocalDate fromDate,
                                                           @Param("limit") int limit);

    /**
     * 影響件数の照会用: アーカイブすれば取り消される ToDo の件数。
     * 述語は {@link #lockOpenShiftLinkedTodosOfArchivedSchedule}（実行時）から、シフト表の状態条件（{@code s.status}。照会時点では
     * PUBLISHED）だけを除いたもの。実行時の述語を変えたらここも揃える（契約 IT の件数一致で固定している）。
     */
    @Query(value = """
            SELECT COUNT(*) FROM todos t
            INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id
            INNER JOIN shift_schedules s ON s.id = sl.schedule_id
            WHERE sl.schedule_id = :scheduleId
              AND t.status IN ('OPEN', 'IN_PROGRESS')
              AND t.deleted_at IS NULL
            """, nativeQuery = true)
    int countOpenShiftLinkedTodosOfSchedule(@Param("scheduleId") Long scheduleId);

    /**
     * CMP-261203-1214: 指定の枠に紐づく、指定ユーザーの個人 TODO のうち、割当解除で取り消した（CANCELLED・理由
     * {@code SHIFT_UNASSIGNED}）未削除のものを取得する。同じ枠に戻された人の ToDo を開き直すために使う。
     * 本人が取り消したもの（理由 NULL）・アーカイブで取り消したもの（{@code SHIFT_ARCHIVED}）は含めない。
     *
     * @param slotId  シフト枠ID（{@code linked_shift_slot_id}）
     * @param userIds 割当に戻されたユーザーID（個人 TODO の {@code scope_id}）
     */
    @Query("""
            SELECT t FROM TodoEntity t
            WHERE t.linkedShiftSlotId = :slotId
              AND t.scopeType = com.mannschaft.app.todo.TodoScopeType.PERSONAL
              AND t.scopeId IN :userIds
              AND t.status = com.mannschaft.app.todo.TodoStatus.CANCELLED
              AND t.cancelReason = com.mannschaft.app.todo.TodoCancelReason.SHIFT_UNASSIGNED
              AND t.deletedAt IS NULL
            """)
    List<TodoEntity> findUnassignedCancelledPersonalShiftSlotTodos(
            @Param("slotId") Long slotId, @Param("userIds") java.util.Collection<Long> userIds);

    /**
     * CMP-261203-1214: 整合バッチ用。公開済み（PUBLISHED）・生存シフト表の生存枠で、<b>いま割当にいる</b>のに、
     * 割当解除で取り消した（CANCELLED・理由 {@code SHIFT_UNASSIGNED}）未削除の個人 TODO がある組を返す
     * （戻された人の ToDo の開き直しの取りこぼしの受け皿）。
     *
     * <p>列: slot_id, user_id, slot_date, start_time, end_time, ends_next_day。割当 JSON の要素は数値・文字列のどちらでも
     * 「いる」と判定する。勤務日が {@code fromDate} 以降の枠だけを返す（日付だけの粗い絞り込み。終わった枠の精密な除外は
     * 呼び出し側が {@code ShiftSlotWorkTime#hasEnded} で行う。生 SQL で {@code end_time} を比べてはならない）。</p>
     *
     * <p><b>ドメイン越境について</b>: 整合検出は ToDo と割当のズレそのものを見る処理なので、shift ドメインの表を
     * 読み取りで JOIN する（書き込みは自ドメインの TODO だけ）。</p>
     */
    @Query(value = """
            SELECT sl.id, t.scope_id, sl.slot_date, sl.start_time, sl.end_time, sl.ends_next_day
            FROM todos t
            INNER JOIN shift_slots sl ON sl.id = t.linked_shift_slot_id AND sl.deleted_at IS NULL
            INNER JOIN shift_schedules s ON s.id = sl.schedule_id
              AND s.deleted_at IS NULL AND s.status = 'PUBLISHED'
            WHERE t.linked_shift_slot_id IS NOT NULL
              AND t.scope_type = 'PERSONAL'
              AND t.status = 'CANCELLED'
              AND t.cancel_reason = 'SHIFT_UNASSIGNED'
              AND t.deleted_at IS NULL
              AND sl.slot_date >= :fromDate
              AND (COALESCE(JSON_CONTAINS(sl.assigned_user_ids, CAST(t.scope_id AS JSON)), 0) = 1
                   OR COALESCE(JSON_CONTAINS(sl.assigned_user_ids, JSON_QUOTE(CAST(t.scope_id AS CHAR))), 0) = 1)
            ORDER BY sl.slot_date DESC, t.id
            LIMIT :limit
            """, nativeQuery = true)
    List<Object[]> findReassignedUnassignedCancelledShiftSlotTodos(
            @Param("limit") int limit, @Param("fromDate") LocalDate fromDate);
}
