package com.mannschaft.app.shift.service;

import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleKind;
import com.mannschaft.app.common.scopelifecycle.ScopeLifecycleLockService;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.BulkCreateShiftSlotRequest;
import com.mannschaft.app.shift.dto.CreateShiftSlotRequest;
import com.mannschaft.app.shift.dto.ShiftSlotResponse;
import com.mannschaft.app.shift.dto.SlotAssignmentMoveRequest;
import com.mannschaft.app.shift.dto.SlotAssignmentMoveResponse;
import com.mannschaft.app.shift.dto.SlotAssignmentPatchRequest;
import com.mannschaft.app.shift.dto.UpdateShiftSlotRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * シフト枠の <b>認可ファサード</b>（トランザクションの外）。
 *
 * <p>CMP-260923-0954 W6a: 認可（{@code AccessControlService} / {@code ScopeConcealingAccessGate}）を
 * {@code @Transactional} の外へ出す。本クラスは {@code @Transactional} を<b>付けない</b>（クラスにもメソッドにも）。
 * 流れは「{@link ShiftSlotService} の readOnly な scope 解決（自ドメインのみ・FOR UPDATE なし）→ 認可 →
 * {@link ShiftSlotService} の tx 本体（中で親スケジュールを FOR UPDATE で読み直す）」。
 * Controller は本クラスだけを呼ぶ。</p>
 *
 * <h3>認可表（是正前の契約から変えていない。ただし K5 で親だけ削除済みの枠起点 EP は SHIFT_002 に揃えた）</h3>
 * <pre>
 * 主体＼EP                  枠一覧(scheduleId)  作成/一括作成(scheduleId)  更新/割当/削除(slotId)
 * 部外者(越境)              404 SHIFT_001       404 SHIFT_001              404 SHIFT_002
 * 同チーム SUPPORTER        403 COMMON_002      403 COMMON_002             403 COMMON_002
 * 同チーム一般メンバー      200(公開済みのみ)   403 COMMON_002             403 COMMON_002
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN  200   201                        200/204
 * MANAGE_SHIFTS 無しの DEPUTY_ADMIN  一覧は切替OFF=一般メンバーと同じ／閲覧切替ON=管理者の形。作成等は 403 COMMON_002
 * user_roles のみの ADMIN   200                 201                        200/204
 * user_roles のみの DEPUTY_ADMIN（MANAGE_SHIFTS 無し・切替 OFF） 403 COMMON_002（所属者。越境の 404 にはしない）  403 COMMON_002  403 COMMON_002
 * SYSTEM_ADMIN(チームロール無し) 部外者と同じ（CMP-261125-2114: SYSTEM_ADMIN を特別扱いしない）
 * （枠間移動 POST /slots/{slotId}/assignments/move は「更新/割当/削除」列と同じ。移動先の不在・別シフト表・
 *  別チームも 404 SHIFT_002。CMP-261010-1432）
 * 対象不在                  404 SHIFT_001       404 SHIFT_001              404 SHIFT_002
 * 親だけ削除済み            404 SHIFT_001       404 SHIFT_001              404 SHIFT_002（是正前は SHIFT_001）
 * </pre>
 * <p>枠一覧の未公開（DRAFT・ARCHIVED で publishedAt なし）は、一般メンバーには 404 SHIFT_001
 * （越境・SUPPORTER の判定の後。SUPPORTER は公開状態に依らず 403）、COLLECTING・ADJUSTING は割当だけ伏せる。</p>
 */
@Service
@RequiredArgsConstructor
public class ShiftSlotFacade {

    private static final String TEAM = "TEAM";

    private final ShiftSlotService slotService;
    private final ScopeLifecycleLockService scopeLifecycleLockService;
    private final TeamWaiverScopeLifecycleQuery teamLifecycleQuery;
    private final ShiftManageAccessGate manageGate;
    private final AccessControlService accessControlService;
    private final UserStatusLookupService userStatusLookupService;

    /**
     * スケジュールのシフト枠一覧を取得する。
     *
     * @param scheduleId スケジュールID
     * @param userId     操作者ユーザーID
     * @return シフト枠一覧
     */
    public List<ShiftSlotResponse> listSlots(Long scheduleId, Long userId) {
        ShiftScheduleScope scope = slotService.resolveScheduleScope(scheduleId);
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
        return slotService.listSlots(scheduleId, privileged);
    }

    /**
     * シフト枠を作成する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param scheduleId スケジュールID
     * @param req        作成リクエスト
     * @param userId     操作者ユーザーID
     * @return 作成されたシフト枠
     */
    public ShiftSlotResponse createSlot(Long scheduleId, CreateShiftSlotRequest req, Long userId) {
        ScopeSave scope = requireScheduleSave(scheduleId, userId);
        return slotService.createSlot(scheduleId, req, scope.teamId(), scope.generation());
    }

    /**
     * シフト枠を一括作成する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param scheduleId スケジュールID
     * @param req        一括作成リクエスト
     * @param userId     操作者ユーザーID
     * @return 作成されたシフト枠一覧
     */
    public List<ShiftSlotResponse> bulkCreateSlots(Long scheduleId, BulkCreateShiftSlotRequest req, Long userId) {
        ScopeSave scope = requireScheduleSave(scheduleId, userId);
        return slotService.bulkCreateSlots(scheduleId, req, scope.teamId(), scope.generation());
    }

    /**
     * シフト枠を更新する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param slotId シフト枠ID
     * @param req    更新リクエスト
     * @param userId 操作者ユーザーID
     * @return 更新されたシフト枠
     */
    public ShiftSlotResponse updateSlot(Long slotId, UpdateShiftSlotRequest req, Long userId) {
        ScopeSave scope = requireSlotSave(slotId, userId);
        Long teamId = scope.teamId();
        // 置換で新たに入る人の検査は、親・枠のロック取得後の現在値との差分に対して tx の中で行う（並行 PATCH 対策）。
        return slotService.updateSlot(slotId, req, userId, newIds -> requireAssignableMembers(newIds, teamId), scope.teamId(), scope.generation());
    }

    /**
     * シフト枠の割当ユーザーを差分更新する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param slotId  シフト枠ID
     * @param request 差分割当リクエスト
     * @param userId  操作者ユーザーID
     * @return 更新後のシフト枠レスポンス
     */
    public ShiftSlotResponse patchSlotAssignments(Long slotId, SlotAssignmentPatchRequest request, Long userId) {
        ScopeSave scope = requireSlotSave(slotId, userId);
        Long teamId = scope.teamId();
        requireAssignableMembers(request.addUserIds(), teamId);
        return slotService.patchSlotAssignments(slotId, request, userId, scope.teamId(), scope.generation());
    }

    /**
     * 割当メンバーを同じシフト表の別の枠へ 1 トランザクションで移す（CMP-261010-1432 P）。
     *
     * <p>認可は移動元の枠に対して {@link #patchSlotAssignments} と同じ（越境・不在は {@code SHIFT_002}、
     * 同チームの非管理者は 403）。移動先の所属照合は認可の後に tx 本体で行う（不在・別シフト表・別チームは
     * いずれも {@code SHIFT_002}）。</p>
     *
     * @param slotId  移動元の枠 ID
     * @param request 移動リクエスト
     * @param userId  操作者ユーザー ID
     * @return 両枠の更新後の状態
     */
    public SlotAssignmentMoveResponse moveAssignment(Long slotId, SlotAssignmentMoveRequest request, Long userId) {
        ScopeSave scope = requireSlotSave(slotId, userId);
        Long teamId = scope.teamId();
        // 移動先に新たに入る人。移動元に居る間に脱退・SUPPORTER 化した人を、別の枠へ持ち込ませない。
        requireAssignableMembers(List.of(request.userId()), teamId);
        return slotService.moveAssignment(slotId, request, userId, scope.teamId(), scope.generation());
    }

    /**
     * シフト枠を削除する（当該チームの ADMIN、または MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param slotId シフト枠ID
     * @param userId 操作者ユーザーID
     */
    public void deleteSlot(Long slotId, Long userId) {
        ScopeSave scope = requireSlotSave(slotId, userId);
        slotService.deleteSlot(slotId, scope.teamId(), scope.generation());
    }

    /** スケジュール起点の管理操作の認可。越境は不在と同一の {@code SHIFT_001}、権限不足は 403。 */
    private ScopeSave requireScheduleSave(Long scheduleId, Long userId) {
        ShiftScheduleScope scope = slotService.resolveScheduleScope(scheduleId);
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, scope.teamId());
        manageGate.requireManageOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        requireLiveTeam(scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        return new ScopeSave(scope.teamId(), generation);
    }

    /**
     * 枠起点の管理操作の認可。枠・親スケジュールの不在はどちらも {@code SHIFT_002}、越境も {@code SHIFT_002}、
     * 権限不足は 403。
     */
    private ScopeSave requireSlotSave(Long slotId, Long userId) {
        Long teamId = slotService.resolveSlotTeamId(slotId);
        long generation = scopeLifecycleLockService.readGeneration(ScopeLifecycleKind.TEAM, teamId);
        manageGate.requireManageOrConceal(userId, teamId, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        requireLiveTeam(teamId, ShiftErrorCode.SHIFT_SLOT_NOT_FOUND);
        return new ScopeSave(teamId, generation);
    }

    private void requireLiveTeam(Long teamId, ShiftErrorCode code) {
        if (teamLifecycleQuery.readCommittedState(teamId).filter(state -> !state.deleted()).isEmpty()) {
            throw new BusinessException(code);
        }
    }

    /** 認可前の世代を業務 TX まで保持し、削除・復元後の再認可にすり替えない。 */
    private record ScopeSave(Long teamId, long generation) { }

    /**
     * 割当の追加先が、枠のシフト表のチームの現役メンバー（MEMBER 以上・SUPPORTER でない・ACTIVE）であることを検査する
     * （CMP-261123-1821）。操作者の権限とは別の検査で、他チーム・非所属・不在のユーザーは同一の
     * {@code SHIFT_049} にして、ユーザー ID の存在オラクルにしない。1人でも不適格なら全体を拒否する。
     */
    private void requireAssignableMembers(List<Long> addUserIds, Long teamId) {
        if (addUserIds == null) {
            return;
        }
        for (Long addUserId : addUserIds.stream().distinct().toList()) {
            if (addUserId == null
                    || !accessControlService.isRegularMemberOrAbove(addUserId, teamId, TEAM)
                    || !userStatusLookupService.isActive(addUserId)) {
                throw new BusinessException(ShiftErrorCode.ASSIGNEE_NOT_TEAM_MEMBER);
            }
        }
    }
}
