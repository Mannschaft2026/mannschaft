package com.mannschaft.app.todo.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.todo.TodoPriority;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.entity.TodoAssigneeEntity;
import com.mannschaft.app.todo.entity.TodoEntity;
import com.mannschaft.app.todo.repository.TodoAssigneeRepository;
import com.mannschaft.app.todo.repository.TodoRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * シフト枠の担当者に、枠連動の個人 TODO を作る ToDo ドメインの Service（CMP-261202-1521）。
 *
 * <p>TX はこの Service に閉じ、シフト側（{@code ShiftToTaskService}）は値を組み立てて呼ぶだけにする
 * （シフトは ToDo の Repository・Entity に触れない）。</p>
 *
 * <h2>作り方</h2>
 * <ul>
 *   <li>作る ToDo は {@code linked_schedule_id = NULL}（この列は予定 {@code schedules} との連携専用で UNIQUE。
 *       シフト表の ID を入れると 2 件目以降が UNIQUE 違反になっていた）、{@code linked_shift_slot_id} = 枠、
 *       scope は PERSONAL / 本人</li>
 *   <li>既存の (枠, 担当者) の組は 1 回のクエリで取り、無い組だけを作る（取消済み・論理削除済みも「在る」扱い。
 *       本番の UNIQUE {@code uq_shift_slot_user} の対象で、取り消した ToDo を作り直さない）</li>
 *   <li>1 組ごとに {@code REQUIRES_NEW} で作る。1 組の失敗（UNIQUE 違反の競合・DB 障害）で他の組と呼び出し元の TX を
 *       壊さず、失敗は件数で返す。失敗した組は整合バッチ（{@link #createMissingForPublishedSchedules}）が後で作る</li>
 *   <li>終わった勤務枠（勤務の終了時刻が現在以前。{@code ends_next_day} なら翌日の終了時刻。JST）には作らない
 *       （担当者行が無く、期限超過通知が公開者へ毎日届くため）。公開時も整合バッチも同じ判定（{@link #hasEnded}）。
 *       判定は Hibernate を通した {@code LocalTime} で行い、生 SQL では比べない（{@code hibernate.jdbc.time_zone=UTC}
 *       のため生の列値は 9 時間ずれている）</li>
 *   <li>作る直前に枠を共有ロックして、その人がまだ割り当てられていることを確かめる（外されていたら作らずスキップ。
 *       割当解除の取消側と対称）</li>
 *   <li>ARCHIVED のシフト表には OPEN の ToDo を作らない（AC-5）。シフト表の行を共有ロックして状態を確かめるので、
 *       作成中に ARCHIVED へ遷移する操作はこの TX のコミットを待つ（遷移後の取消が作った ToDo を拾う）</li>
 * </ul>
 *
 * <p><b>ドメイン越境について</b>: 枠・シフト表の状態確認と整合検出は shift ドメインの表を native SQL で読む
 * （読み取りのみ。書き込みは自ドメインの TODO だけ）。</p>
 */
@Slf4j
@Service
public class ShiftSlotTodoCreateService {

    private final TodoRepository todoRepository;
    private final TodoAssigneeRepository todoAssigneeRepository;
    private final Clock clock;
    private final TransactionTemplate requiresNewTx;

    public ShiftSlotTodoCreateService(TodoRepository todoRepository, TodoAssigneeRepository todoAssigneeRepository,
                                      PlatformTransactionManager txManager, Clock clock) {
        this.todoRepository = todoRepository;
        this.todoAssigneeRepository = todoAssigneeRepository;
        this.clock = clock;
        this.requiresNewTx = new TransactionTemplate(txManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 作成対象の 1 組（枠 × 担当者）。値だけを運ぶ（シフトの Entity を渡さない）。
     *
     * <p>時刻は Hibernate を通して得た値（Entity、または Hibernate 経由で読んだ native クエリの結果）を渡すこと。
     * 生 SQL の列値は {@code hibernate.jdbc.time_zone=UTC} のため 9 時間前にずれている（終了判定に使えない）。</p>
     *
     * @param slotId      シフト枠ID（{@code linked_shift_slot_id}）
     * @param userId      担当者のユーザーID（個人の ToDo の {@code scope_id}）
     * @param slotDate    勤務日（期限日）
     * @param startTime   勤務開始時刻（期限時刻）
     * @param endTime     勤務終了時刻
     * @param endsNextDay 終了が勤務日の翌日か（日跨ぎ）
     */
    public record SlotAssignee(Long slotId, Long userId, LocalDate slotDate, LocalTime startTime, LocalTime endTime,
                               boolean endsNextDay) {

        /** 勤務の終了日時（JST の壁時計）。日跨ぎなら勤務日の翌日の終了時刻。 */
        public LocalDateTime shiftEndAt() {
            return ShiftSlotWorkTime.shiftEndAt(slotDate, endTime, endsNextDay);
        }
    }

    /**
     * 作成結果の件数。
     *
     * @param created 新規に作った組の数
     * @param skipped すでに ToDo が在る（取消済み含む）、または ARCHIVED・削除済みの枠のため作らなかった組の数
     * @param failed  作成に失敗した組の数（他の組は止めない）
     */
    public record CreateResult(int created, int skipped, int failed) {
    }

    private enum PairOutcome { CREATED, SKIPPED }

    /**
     * 渡された組のうち、枠連動の個人 TODO がまだ無い組だけを作る（冪等）。
     * 1 組の失敗で他の組を止めず、失敗は件数で返す。
     *
     * @param assignees 枠 × 担当者
     * @param createdBy 作成者（公開操作者）
     * @return 作成・スキップ・失敗の件数
     */
    public CreateResult createMissingPersonalTodos(List<SlotAssignee> assignees, Long createdBy) {
        if (assignees == null || assignees.isEmpty()) {
            return new CreateResult(0, 0, 0);
        }
        // 同じ組が重複して渡されても 1 回だけ扱う
        Set<String> seen = new HashSet<>();
        List<SlotAssignee> unique = new ArrayList<>();
        for (SlotAssignee a : assignees) {
            if (seen.add(key(a.slotId(), a.userId()))) {
                unique.add(a);
            }
        }
        Set<Long> slotIds = new LinkedHashSet<>();
        Set<Long> userIds = new LinkedHashSet<>();
        unique.forEach(a -> {
            slotIds.add(a.slotId());
            userIds.add(a.userId());
        });
        Set<String> existing = existingPairs(slotIds, userIds);
        LocalDateTime now = nowJst();

        int created = 0;
        int skipped = 0;
        int failed = 0;
        for (SlotAssignee a : unique) {
            if (existing.contains(key(a.slotId(), a.userId())) || hasEnded(a, now)) {
                skipped++;
                continue;
            }
            try {
                PairOutcome outcome = requiresNewTx.execute(tx -> createOne(a, createdBy));
                if (outcome == PairOutcome.CREATED) {
                    created++;
                } else {
                    skipped++;
                }
            } catch (Exception e) {
                // 競合（同時に別経路が作った）なら在るので「作らなかった」。それ以外は失敗として数える。
                if (existingPairs(Set.of(a.slotId()), Set.of(a.userId())).contains(key(a.slotId(), a.userId()))) {
                    skipped++;
                    log.debug("シフト ToDo 作成: 同時に作成済み slotId={}, userId={}", a.slotId(), a.userId());
                } else {
                    failed++;
                    log.warn("シフト ToDo 作成失敗（整合バッチが後で作る）: slotId={}, userId={}",
                            a.slotId(), a.userId(), e);
                }
            }
        }
        if (failed > 0) {
            log.error("シフト ToDo 作成: 失敗あり 作成={}, スキップ={}, 失敗={}", created, skipped, failed);
        }
        return new CreateResult(created, skipped, failed);
    }

    private PairOutcome createOne(SlotAssignee a, Long createdBy) {
        // シフト表・枠の行を共有ロックして、ARCHIVED でないシフト表の生存枠に、その人がまだ割り当てられている
        // ときだけ作る（AC-5。割当解除の取消側と対称）。終わった枠の判定は呼び出し元で済ませている
        if (todoRepository.lockAssignedLiveSlotOfNonArchivedSchedule(a.slotId(), a.userId()).isEmpty()) {
            return PairOutcome.SKIPPED;
        }
        TodoEntity todo = todoRepository.saveAndFlush(TodoEntity.builder()
                .scopeType(TodoScopeType.PERSONAL)
                .scopeId(a.userId())
                .title("シフト勤務: " + a.slotDate() + " " + a.startTime() + "〜" + a.endTime())
                .dueDate(a.slotDate())
                .dueTime(a.startTime())
                .priority(TodoPriority.MEDIUM)
                .status(TodoStatus.OPEN)
                .linkedShiftSlotId(a.slotId())
                .createdBy(createdBy)
                .build());
        // 本人の担当者行を同じ TX で作る（CMP-261202-1548 AC-1）。マイ TODO・詳細・状態変更・期限通知は担当者行を経由する。
        // 失敗すれば例外がこの REQUIRES_NEW の TX ごと ToDo をロールバックし、呼び出し元が failed として数える
        todoAssigneeRepository.saveAndFlush(TodoAssigneeEntity.builder()
                .todoId(todo.getId())
                .userId(a.userId())
                .assignedBy(createdBy)
                .build());
        return PairOutcome.CREATED;
    }

    /** 現在時刻（JST の壁時計）。 */
    private LocalDateTime nowJst() {
        return LocalDateTime.now(clock.withZone(UserZoneLocalDateTimeParser.SERVER_ZONE));
    }

    /**
     * 勤務が終わった枠か（終了日時が現在以前）。終了判定はここだけで行う（公開時の作成・整合バッチで共通）。
     *
     * <p>生 SQL で比べない理由: {@code hibernate.jdbc.time_zone=UTC} のため、Entity 経由で保存した
     * {@code shift_slots.start_time / end_time} の生の列値は 9 時間前にずれている（18:00 → 生値 09:00:00。実測）。
     * Hibernate を通して得た {@link LocalTime}（JST の壁時計）で判定する。</p>
     */
    static boolean hasEnded(SlotAssignee a, LocalDateTime nowJst) {
        return ShiftSlotWorkTime.hasEnded(a.slotDate(), a.endTime(), a.endsNextDay(), nowJst);
    }

    private Set<String> existingPairs(Set<Long> slotIds, Set<Long> userIds) {
        Set<String> result = new HashSet<>();
        for (Object[] row : todoRepository.findExistingShiftSlotPersonalPairs(slotIds, userIds)) {
            result.add(key(((Number) row[0]).longValue(), ((Number) row[1]).longValue()));
        }
        return result;
    }

    private static String key(Long slotId, Long userId) {
        return slotId + "/" + userId;
    }

    /**
     * 整合バッチ用: 公開済み（PUBLISHED）・生存枠の担当者で、枠連動の個人 TODO が無い組を作る（取りこぼしの受け皿。
     * 公開時の作成が失敗した、イベントが捨てられた場合に、状態だけを見て収束させる）。冪等。
     * 作成者はシフト表の公開者（無ければ作成者）。
     *
     * @param limit 1 回に扱う組の上限（残りは次回が拾う）
     * @return 作成・スキップ・失敗の件数
     */
    public CreateResult createMissingForPublishedSchedules(int limit) {
        // SQL 側は勤務日だけの粗い絞り込み（DATE は JDBC のゾーン変換でずれない。日跨ぎ枠のため前日から）。
        // 終了時刻の精密な判定は createMissingPersonalTodos の hasEnded（Hibernate 経由の LocalTime）で行う
        LocalDate fromDate = nowJst().toLocalDate().minusDays(1);
        List<Object[]> rows = todoRepository.findMissingShiftSlotPersonalTodos(limit, fromDate);
        int created = 0;
        int skipped = 0;
        int failed = 0;
        // 作成者ごとにまとめて渡す（列: slot_id, user_id, slot_date, start_time, end_time, ends_next_day, created_by）
        Map<Long, List<SlotAssignee>> byCreator = new LinkedHashMap<>();
        for (Object[] r : rows) {
            byCreator.computeIfAbsent(((Number) r[6]).longValue(), k -> new ArrayList<>()).add(new SlotAssignee(
                    ((Number) r[0]).longValue(), ((Number) r[1]).longValue(),
                    ShiftSlotWorkTime.toLocalDate(r[2]), ShiftSlotWorkTime.toLocalTime(r[3]),
                    ShiftSlotWorkTime.toLocalTime(r[4]), ShiftSlotWorkTime.toBoolean(r[5])));
        }
        for (Map.Entry<Long, List<SlotAssignee>> entry : byCreator.entrySet()) {
            CreateResult result = createMissingPersonalTodos(entry.getValue(), entry.getKey());
            created += result.created();
            skipped += result.skipped();
            failed += result.failed();
        }
        if (created > 0 || failed > 0) {
            log.warn("シフト ToDo 整合: 作り漏れを作成 作成={}, スキップ={}, 失敗={}", created, skipped, failed);
        }
        return new CreateResult(created, skipped, failed);
    }

    /**
     * 同じ枠に戻された人の、割当解除で取り消した個人 TODO を開き直す（CMP-261203-1214。マスター裁定: 作り直さない）。
     *
     * <p>取消済みの行も {@code uq_shift_slot_user (linked_shift_slot_id, scope_id)} の対象なので、戻された人に新しい行は
     * 作れない（作ると一意制約に当たる）。取り消した行を OPEN に戻す（{@link TodoEntity#reopenAfterReassigned}）。</p>
     *
     * <ul>
     *   <li>対象は、枠 × 人の個人 ToDo のうち CANCELLED・理由 {@code SHIFT_UNASSIGNED}・未削除のものだけ。本人が取り消したもの
     *       （理由 NULL）とアーカイブで取り消したもの（{@code SHIFT_ARCHIVED}）は開き直さない</li>
     *   <li>終わった枠は対象外（判定は {@link ShiftSlotWorkTime#hasEnded}。生 SQL で時刻を比べない）</li>
     *   <li>開き直す直前に枠・シフト表を共有ロックし、その人がまだ割り当てられていて、シフト表が ARCHIVED でないことを確かめる
     *       （作成側と対称。外されていたら開き直さない）</li>
     *   <li>1 組ごとに {@code REQUIRES_NEW}。1 組の失敗で他の組を止めず、失敗は整合バッチが後で拾う</li>
     * </ul>
     *
     * <p>ToDo が無い人は対象外（作成は {@link #createMissingPersonalTodos} の役目。呼び出し側は本メソッドの後に呼ぶ）。</p>
     *
     * @param assignees 枠 × 戻された人
     * @return 開き直した件数
     */
    public int reopenCancelledForReassigned(List<SlotAssignee> assignees) {
        if (assignees == null || assignees.isEmpty()) {
            return 0;
        }
        Set<String> seen = new HashSet<>();
        LocalDateTime now = nowJst();
        int reopened = 0;
        for (SlotAssignee a : assignees) {
            if (!seen.add(key(a.slotId(), a.userId())) || hasEnded(a, now)) {
                continue;
            }
            try {
                Integer count = requiresNewTx.execute(tx -> reopenOne(a));
                reopened += count == null ? 0 : count;
            } catch (Exception e) {
                log.warn("シフト ToDo の開き直しに失敗（整合バッチが後で開き直す）: slotId={}, userId={}",
                        a.slotId(), a.userId(), e);
            }
        }
        return reopened;
    }

    private int reopenOne(SlotAssignee a) {
        if (todoRepository.lockAssignedLiveSlotOfNonArchivedSchedule(a.slotId(), a.userId()).isEmpty()) {
            return 0;
        }
        List<TodoEntity> targets = todoRepository.findUnassignedCancelledPersonalShiftSlotTodos(
                a.slotId(), List.of(a.userId()));
        targets.forEach(TodoEntity::reopenAfterReassigned);
        todoRepository.saveAll(targets);
        if (!targets.isEmpty()) {
            log.info("割当に戻された人の個人 TODO を開き直し: slotId={}, userId={}, 件数={}",
                    a.slotId(), a.userId(), targets.size());
        }
        return targets.size();
    }

    /**
     * 整合バッチ用: 公開済み・生存枠の担当者で、割当解除で取り消した個人 TODO が残っている組を開き直す
     * （取りこぼしの受け皿。{@code ShiftAssignmentAddedListener} の失敗・イベントの脱落を状態だけで収束させる）。冪等。
     *
     * @param limit 1 回に扱う組の上限（残りは次回が拾う）
     * @return 開き直した件数
     */
    public int reopenReassignedCancelledTodos(int limit) {
        LocalDate fromDate = nowJst().toLocalDate().minusDays(1);
        List<SlotAssignee> assignees = new ArrayList<>();
        for (Object[] r : todoRepository.findReassignedUnassignedCancelledShiftSlotTodos(limit, fromDate)) {
            assignees.add(new SlotAssignee(
                    ((Number) r[0]).longValue(), ((Number) r[1]).longValue(),
                    ShiftSlotWorkTime.toLocalDate(r[2]), ShiftSlotWorkTime.toLocalTime(r[3]),
                    ShiftSlotWorkTime.toLocalTime(r[4]), ShiftSlotWorkTime.toBoolean(r[5])));
        }
        int reopened = reopenCancelledForReassigned(assignees);
        if (reopened > 0) {
            log.warn("シフト ToDo 整合: 割当に戻された人の取消済み ToDo を開き直し 件数={}", reopened);
        }
        return reopened;
    }
}
