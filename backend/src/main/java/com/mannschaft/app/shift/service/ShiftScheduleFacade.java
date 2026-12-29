package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.ShiftStatusImpactAction;
import com.mannschaft.app.shift.dto.ShiftStatusImpactResponse;
import com.mannschaft.app.todo.service.ShiftScheduleTodoArchiveService;
import com.mannschaft.app.shift.dto.CreateShiftScheduleRequest;
import com.mannschaft.app.shift.dto.ManualRemindResponse;
import com.mannschaft.app.shift.dto.ShiftScheduleResponse;
import com.mannschaft.app.shift.dto.ShiftScheduleSummaryResponse;
import com.mannschaft.app.shift.dto.UpdateShiftScheduleRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * シフトスケジュールの <b>認可ファサード</b>（トランザクションの外）。手動リマインドもここに置く。
 *
 * <p>CMP-260923-0954 W6a: 認可（{@code AccessControlService} / {@code ScopeConcealingAccessGate}）を
 * {@code @Transactional} の外へ出す。本クラスは {@code @Transactional} を<b>付けない</b>（クラスにもメソッドにも）。
 * 流れは「{@link ShiftScheduleService#resolveScope} の readOnly な scope 解決（自ドメインのみ・FOR UPDATE なし）→
 * 認可 → {@link ShiftScheduleService} / {@link ShiftPreferenceReminderBatchService} の tx 本体（中で読み直す）」。
 * Controller は本クラスだけを呼ぶ。名前を {@code *AccessService} / {@code *AccessGate} にしないのは、
 * 呼んだだけで認可シグナル扱いになり本クラス内の認可漏れを AuthzControllerGuard が見逃すのを避けるため。
 * 管理操作の判定は {@link ShiftManageAccessGate}（ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN だけ）。</p>
 *
 * <h3>認可表（未公開の詳細・サマリ・影響件数は後述の 404 秘匿を適用）</h3>
 * <pre>
 * 主体＼EP                  一覧(teamId)   詳細(id)         作成(teamId)    更新/削除/遷移/サマリ/複製/remind(id)
 * 部外者(越境)              403 COMMON_002 404 SHIFT_001    403 COMMON_002  404 SHIFT_001（remind も。是正前は 403）
 * 同チーム SUPPORTER        403 COMMON_002 403 COMMON_002   403 COMMON_002  403 COMMON_002
 * 同チーム一般メンバー      200            200              403 COMMON_002  403 COMMON_002
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN  200(全件)  200  201             200/204/201
 * MANAGE_SHIFTS 無しの DEPUTY_ADMIN  切替OFF=一般メンバーと同じ／閲覧切替ON=閲覧だけ管理者の形（一覧・詳細・サマリ）。
 *                           作成・更新・削除・遷移・複製・remind は切替に関わらず 403 COMMON_002
 * user_roles のみの ADMIN   403 COMMON_002 403 COMMON_002   403 COMMON_002  403 COMMON_002（在籍を要求する。CMP-261125-2114）
 * user_roles のみの DEPUTY_ADMIN（MANAGE_SHIFTS 無し・切替 OFF） 一覧 403／詳細 403 COMMON_002（所属者。越境の 404 にはしない）／
 *                           作成・更新等も 403 COMMON_002（MANAGE_SHIFTS 無し）。在籍していないので一般メンバーとしても見られない
 * SYSTEM_ADMIN(チームロール無し) 一覧 403 COMMON_002／他は部外者と同じ（CMP-261125-2114: SYSTEM_ADMIN を特別扱いしない）
 * 対象不在・親削除済み      (n/a)          404 SHIFT_001    (n/a)           404 SHIFT_001
 * </pre>
 * <p>未公開（DRAFT・ARCHIVED で publishedAt なし）の詳細・サマリ・影響件数（status-impact）は、閲覧権限
 * （{@link ShiftManageAccessGate#canView}）の無い一般メンバーには 404 SHIFT_001 へ寄せる（存在オラクル対策。
 * CMP-260905-1630。共通の入口は {@link ShiftManageAccessGate#concealHiddenFromNonViewer}）。影響件数は action 不正の
 * 400・状態不一致の 409 より先に隠す。SUPPORTER と user_roles のみの管理者は公開状態に依らず既存の 403 を維持する。
 * 更新・削除・遷移・複製・remind・アーカイブ解除（書込系）の一般メンバーへの 403 は今回の対象外（未公開でも 403）。
 * 一覧・作成は {@code ?teamId=} 直接指定なので越境も不在も 403 のまま（隠さない）。</p>
 */
@Service
@RequiredArgsConstructor
public class ShiftScheduleFacade {

    private static final String TEAM = "TEAM";
    private static final long PUBLICATION_RETRY_BUDGET_NANOS = Duration.ofSeconds(1).toNanos();
    private static final long PUBLICATION_RETRY_INTERVAL_NANOS = Duration.ofMillis(50).toNanos();

    private final ShiftScheduleService scheduleService;
    private final ShiftPreferenceReminderBatchService reminderService;
    private final ShiftManageAccessGate manageGate;
    private final AccessControlService accessControlService;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    /** CMP-261115-1821: 公開の予算連動判定の値を公開 TX の外で取得する口（実装は shiftbudget）。 */
    private final ShiftPublicationBudgetContextPort publicationBudgetContextPort;
    /** CMP-261203-1211 PR-2: 影響件数の照会は ToDo の取消・再開と同じ述語を ToDo ドメインの Service で数える。 */
    private final ShiftScheduleTodoArchiveService todoArchiveService;

    /**
     * チームのシフトスケジュール一覧を取得する（期間指定は {@code from}・{@code to} が両方あるとき）。
     *
     * <p>当該チームの非 SUPPORTER メンバーのみ。それ以外（チームロールを持たない SYSTEM_ADMIN を含む）は
     * 403（{@code COMMON_002}）。管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、または閲覧切替 ON の
     * DEPUTY_ADMIN）は未公開も含めて全量、一般メンバーは公開済みのみ。</p>
     *
     * @param teamId チームID
     * @param from   期間開始（null なら期間指定なし）
     * @param to     期間終了（null なら期間指定なし）
     * @param userId 操作者ユーザーID
     * @return シフトスケジュール一覧
     */
    public List<ShiftScheduleResponse> listSchedules(Long teamId, LocalDate from, LocalDate to, Long userId) {
        // ?teamId= 直接指定のため越境・権限不足とも 403。SYSTEM_ADMIN を特別扱いしない（§3.6）。
        // 在籍の判定は共通の門（在籍 かつ 親チーム上限の内側。CMP-261124-0159 PR-W5）。
        if (!manageGate.canAccessContent(userId, teamId)
                || accessControlService.isSupporter(userId, teamId, TEAM)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        boolean privileged = manageGate.canView(userId, teamId);
        if (from != null && to != null) {
            return scheduleService.listSchedulesByPeriod(teamId, from, to, privileged);
        }
        return scheduleService.listSchedules(teamId, privileged);
    }

    /**
     * シフトスケジュールを単体取得する。
     *
     * <p>管理者の形（ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、閲覧切替 ON の DEPUTY_ADMIN。user_roles のみの ADMIN も含む）は常に可。
     * それ以外（チームロールを持たない SYSTEM_ADMIN を含む）は、所属していなければ越境として 404、
     * SUPPORTER は公開状態に依らず 403、その後に未公開なら 404（SUPPORTER に応答差で公開状態を読ませない）。</p>
     *
     * @param id     スケジュールID
     * @param userId 操作者ユーザーID
     * @return シフトスケジュール
     */
    public ShiftScheduleResponse getSchedule(Long id, Long userId) {
        ShiftScheduleScope scope = scheduleService.resolveScope(id);
        boolean privileged = manageGate.canView(userId, scope.teamId());
        if (!privileged) {
            // 越境は不在と同じ 404、SUPPORTER は公開状態に依らず一律 403、未公開の 404 はその後
            // （SUPPORTER に 404/403 の差で公開状態を読ませない。CMP-260826-2127 D-2127-1）。
            // 所属していない（越境）は不在と同じ 404、所属しているが在籍していない（user_roles のみの副管理者等）は 403。
            manageGate.requireMemberOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            if (accessControlService.isSupporter(userId, scope.teamId(), TEAM)) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            if (scope.isHidden()) {
                throw new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
            }
        }
        return scheduleService.getSchedule(id, privileged);
    }

    /**
     * シフトスケジュールを作成する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * <p>{@code ?teamId=} 直接指定のため、越境・不在・権限不足はいずれも 403（{@code COMMON_002}）のまま。</p>
     *
     * @param teamId チームID
     * @param req    作成リクエスト
     * @param userId 作成者ID
     * @return 作成されたシフトスケジュール
     */
    public ShiftScheduleResponse createSchedule(Long teamId, CreateShiftScheduleRequest req, Long userId) {
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, teamId);
        manageGate.requireManage(userId, teamId);
        if (teamLifecycleQuery.readCommittedState(teamId).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return scheduleService.createSchedule(teamId, req, userId, generation);
    }

    /**
     * シフトスケジュールを更新する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param id     スケジュールID
     * @param req    更新リクエスト
     * @param userId 操作者ユーザーID
     * @return 更新されたシフトスケジュール
     */
    public ShiftScheduleResponse updateSchedule(Long id, UpdateShiftScheduleRequest req, Long userId) {
        ShiftScheduleScope scope = scheduleService.resolveScope(id);
        long generation = prepareScheduleSave(scope, userId);
        return scheduleService.updateSchedule(id, req, scope.teamId(), generation);
    }

    /**
     * シフトスケジュールを論理削除する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * <p>親行の FOR UPDATE は認可の後（tx 本体の中）で取る。部外者は他チームの行を掴めない。</p>
     *
     * @param id     スケジュールID
     * @param userId 操作者ユーザーID
     */
    public void deleteSchedule(Long id, Long userId) {
        ShiftScheduleScope scope = scheduleService.resolveScope(id);
        long generation = prepareScheduleSave(scope, userId);
        retryPublicationMutation(() -> {
            scheduleService.deleteSchedule(id, userId, scope.teamId(), generation);
            return null;
        });
    }

    /**
     * シフトスケジュールのステータスを遷移する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param id     スケジュールID
     * @param status 遷移先ステータス
     * @param userId 操作者ID
     * <p>CMP-261115-1821: 公開（PUBLISHED）は、認可の後・公開 TX の前に、現在の枠日付の範囲に重なる予算割当候補と
     * 予算機能の判定を取得して不変の {@link ShiftPublicationBudgetContext} に固定し、公開 TX へ値として渡す。
     * 公開 TX の中から shiftbudget・budget・feature の Repository へ到達させないため（D-3T の新規越境を作らない）。</p>
     *
     * @return 更新されたシフトスケジュール
     */
    public ShiftScheduleResponse transitionStatus(Long id, String status, Long userId) {
        ShiftScheduleScope scope = scheduleService.resolveScope(id);
        long generation = prepareScheduleSave(scope, userId);
        if (ShiftScheduleStatus.PUBLISHED.name().equals(status)) {
            ShiftPublicationBudgetContext budgetContext = loadBudgetContext(scope, id);
            return retryPublicationMutation(() -> scheduleService.transitionStatus(id, status, userId, budgetContext, scope.teamId(), generation));
        }
        if (ShiftScheduleStatus.ARCHIVED.name().equals(status) || ShiftScheduleStatus.ADJUSTING.name().equals(status)) {
            return retryPublicationMutation(() -> scheduleService.transitionStatus(id, status, userId, scope.teamId(), generation));
        }
        return scheduleService.transitionStatus(id, status, userId, scope.teamId(), generation);
    }

    /** TX本体がロールバックして親行を解放した後だけ待つ。競合が続けば既存の409へ畳む。 */
    private static <T> T retryPublicationMutation(Supplier<T> operation) {
        long deadline = System.nanoTime() + PUBLICATION_RETRY_BUDGET_NANOS;
        while (true) {
            try {
                return operation.get();
            } catch (ShiftPublicationReservationBusyException busy) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0 || TransactionSynchronizationManager.isActualTransactionActive()) {
                    throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
                }
                try {
                    TimeUnit.NANOSECONDS.sleep(Math.min(remaining, PUBLICATION_RETRY_INTERVAL_NANOS));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT, interrupted);
                }
                if (deadline - System.nanoTime() <= 0) {
                    throw new BusinessException(ShiftErrorCode.OPTIMISTIC_LOCK_CONFLICT);
                }
            }
        }
    }

    /**
     * シフト表のアーカイブを解除して公開に戻す（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN。
     * CMP-261203-1211 PR-2）。
     *
     * <p>公開と同じく、認可の後・TX の前に予算連動判定の値を固定して TX へ渡す（時給の検証が TX の中から shiftbudget へ
     * 到達しないため）。他チームは 404（SHIFT_001）、管理者でなければ 403。</p>
     *
     * @param id     スケジュールID
     * @param userId 操作者ID
     * @return 更新されたシフトスケジュール
     */
    public ShiftScheduleResponse unarchiveSchedule(Long id, Long userId) {
        ShiftScheduleScope scope = scheduleService.resolveScope(id);
        long generation = prepareScheduleSave(scope, userId);
        ShiftPublicationBudgetContext budgetContext = loadBudgetContext(scope, id);
        return retryPublicationMutation(() -> scheduleService.unarchiveSchedule(id, userId, budgetContext, scope.teamId(), generation));
    }

    /**
     * アーカイブ／アーカイブ解除を実行したときの影響件数を返す（権限は解除と同じ。CMP-261203-1211 PR-2）。
     *
     * <p>ToDo の件数は実行時と同じ述語で数える（ToDo ドメインの Service に任せる）。{@code ARCHIVE} は PUBLISHED のとき、
     * {@code UNARCHIVE} は ARCHIVED のときだけ意味があるので、状態に合わない照会は 409（SHIFT_012）。</p>
     *
     * @param id      スケジュールID
     * @param action  {@code ARCHIVE} / {@code UNARCHIVE}
     * @param userId  操作者ID
     * @return 影響件数
     */
    public ShiftStatusImpactResponse getStatusImpact(Long id, String action, Long userId) {
        ShiftScheduleScope scope = scheduleService.resolveScope(id);
        // CMP-260905-1630: 未公開の秘匿は action 不正（400）・状態不一致（409）・管理者ゲート（403）より先。
        // 一般メンバーに未公開シフト表の実在を 403/400/409 と不在 404 の差で読ませない。
        ShiftManageAccessGate.ViewAccess access =
                manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        // 秘匿ゲートで評価した結果（canManage を含む）を渡し、管理者判定を 2 回評価しない。
        manageGate.requireManageOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access);
        ShiftStatusImpactAction parsed = EnumInputParser.parse(ShiftStatusImpactAction.class, action, "action");
        return switch (parsed) {
            case ARCHIVE -> {
                requireStatus(scope, ShiftScheduleStatus.PUBLISHED);
                yield new ShiftStatusImpactResponse(parsed.name(),
                        todoArchiveService.countCancellableForSchedule(id), 0);
            }
            case UNARCHIVE -> {
                requireStatus(scope, ShiftScheduleStatus.ARCHIVED);
                yield new ShiftStatusImpactResponse(parsed.name(),
                        0, todoArchiveService.countReopenableForSchedule(id));
            }
        };
    }

    private void requireStatus(ShiftScheduleScope scope, ShiftScheduleStatus expected) {
        if (scope.status() != expected) {
            throw new BusinessException(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
        }
    }

    /** 公開・アーカイブ解除に共通の、予算連動判定の値（認可の後・TX の前に固定する）。 */
    private ShiftPublicationBudgetContext loadBudgetContext(ShiftScheduleScope scope, Long id) {
        ShiftSlotDateRange range = scheduleService.findSlotDateRange(id);
        return range.isEmpty()
                ? ShiftPublicationBudgetContext.noSlots()
                : publicationBudgetContextPort.load(scope.teamId(), range.from(), range.to());
    }

    /**
     * 充足状況サマリーを取得する（閲覧扱い: ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、閲覧切替 ON の DEPUTY_ADMIN）。
     *
     * <p>一般メンバーの未公開シフトは不在と同じ 404 で秘匿してから、既存の管理者ゲートを適用する。
     * SUPPORTER は全状態で既存の 403 を維持し、公開状態による応答差を新設しない。</p>
     *
     * @param id     スケジュールID
     * @param userId 操作者ユーザーID
     * @return 日付別・ポジション別の充足状況サマリー
     */
    public ShiftScheduleSummaryResponse getScheduleSummary(Long id, Long userId) {
        ShiftScheduleScope scope = scheduleService.resolveScope(id);
        // 管理者限定でも、未公開への403と不在404との差から存在が分かる。SUPPORTERの既存403は維持する。
        ShiftManageAccessGate.ViewAccess access =
                manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        // サマリーは閲覧扱い（閲覧切替 ON の DEPUTY_ADMIN にも許す）。評価済みの結果を渡し canView を 2 回評価しない。
        manageGate.requireViewOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access);
        return scheduleService.getScheduleSummary(id);
    }

    /**
     * 未提出メンバーへ手動でリマインド通知を送る（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN。COLLECTING のみ）。
     *
     * <p>越境は不在と同じ 404（{@code SHIFT_001}）。是正前は実在の他チーム ID が 403、不在 ID が 404 で
     * 割れていた（存在オラクル）。Valkey の連打防止ロックは認可の後（tx 本体の先頭）で取るので、
     * 部外者は管理者の手動リマインドを塞げない。</p>
     *
     * @param id     スケジュールID
     * @param userId 操作した管理者の ID
     * @return 送信件数と対象ユーザー ID 一覧
     */
    public ManualRemindResponse remindUnsubmitted(Long id, Long userId) {
        requireAdmin(scheduleService.resolveScope(id), userId);
        return reminderService.triggerManualReminder(id, userId);
    }

    /**
     * シフトスケジュールを複製する（複製元の所属チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param id     複製元ID
     * @param userId 作成者ID
     * @return 複製されたシフトスケジュール
     */
    public ShiftScheduleResponse duplicateSchedule(Long id, Long userId) {
        ShiftScheduleScope scope = scheduleService.resolveScope(id);
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, scope.teamId());
        requireAdmin(scope, userId);
        if (teamLifecycleQuery.readCommittedState(scope.teamId()).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        }
        return scheduleService.duplicateSchedule(id, userId, scope.teamId(), generation);
    }

    /**
     * 管理操作の認可。越境は不在と同一の {@code SHIFT_001}、同一チーム内の権限不足は 403。
     *
     * @param scope  認可の前に解決した scope（スケジュール実体由来の teamId）
     * @param userId 操作者
     */
    private void requireAdmin(ShiftScheduleScope scope, Long userId) {
        manageGate.requireManageOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
    }

    /** 認可前に一度だけ採取し、公開予約の再試行でも同じ世代を使う。 */
    private long prepareScheduleSave(ShiftScheduleScope scope, Long userId) {
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, scope.teamId());
        manageGate.requireManageOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        if (teamLifecycleQuery.readCommittedState(scope.teamId()).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        }
        return generation;
    }

}
