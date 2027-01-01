package com.mannschaft.app.shift.service;

import com.mannschaft.app.auth.AuditEventType;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.AdminShiftRequestInputRequest;
import com.mannschaft.app.shift.dto.CreateShiftRequestRequest;
import com.mannschaft.app.shift.dto.ShiftRequestResponse;
import com.mannschaft.app.shift.dto.ShiftRequestSummaryResponse;
import com.mannschaft.app.shift.dto.UpdateShiftRequestRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;

/**
 * シフト希望の <b>認可ファサード</b>（トランザクションの外）。
 *
 * <p>CMP-260923-0954 W1 の作り替え: 認可（{@code ScopeConcealingAccessGate}）を {@code @Transactional} の外へ出す。
 * 本クラスは {@code @Transactional} を<b>付けない</b>（クラスにもメソッドにも）。
 * 流れは「{@link ShiftRequestService} の readOnly な scope 解決（自ドメインのみ）→ 認可 →
 * {@link ShiftRequestService} の tx（中で読み直す。親スケジュール行の FOR UPDATE は認可の後）」。
 * Controller は本クラスを呼ぶ（{@code @SelfScopedEndpoint} の {@code listMyRequests} だけは
 * {@link ShiftRequestService} を直接呼ぶ）。名前を {@code *AccessService} / {@code *AccessGate} にしないのは、
 * 呼んだだけで認可シグナル扱いになり本クラス内の認可漏れを AuthzControllerGuard が見逃すのを避けるため。</p>
 *
 * <h3>認可表（#3461 の契約。他人分の更新・削除は CMP-261229-1304 で是正。{@code ShiftRequestPositionScopeContractIT}・
 * {@code ShiftRequestUpdateDeleteConcealmentContractIT} の期待値と同一）</h3>
 * <pre>
 * 主体＼EP                    一覧/サマリー(scheduleId)  提出(POST)            更新(PATCH)            削除(DELETE)
 * 部外者(非メンバー)          404 SHIFT_001             404 SHIFT_001         404 SHIFT_003          404 SHIFT_003
 * 同チーム SUPPORTER          403 COMMON_002            403 COMMON_002        404 SHIFT_003(他人分)  404 SHIFT_003(他人分)
 * 同チーム一般メンバー        403 COMMON_002（未公開は 404 SHIFT_001）  201  404 SHIFT_003(他人分)  404 SHIFT_003(他人分)
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN  200  201  200(状態次第)  204
 * MANAGE_SHIFTS 無しの DEPUTY_ADMIN  一覧/サマリーは切替OFF=403 COMMON_002（一般メンバーと同じ）・閲覧切替ON=200。
 *                             他人分の更新・削除は閲覧切替ON=403 COMMON_002・OFF=404 SHIFT_003（不在と同一）。
 *                             本人分は一般メンバーと同じ（CMP-261125-2114）
 * 提出者本人                  (一般メンバーと同じ)      201                   200(状態次第)          204
 * SYSTEM_ADMIN(チームロール無し) 部外者と同じ（CMP-261125-2114: SYSTEM_ADMIN を特別扱いしない。一覧/サマリー・提出・更新・削除とも
 *                             越境として 404。チームの ADMIN／MANAGE_SHIFTS 付き DEPUTY・在籍メンバーを兼ねる場合はその立場で判定）
 * user_roles のみの ADMIN     403 COMMON_002（在籍を要求）  403 COMMON_002   404 SHIFT_003          404 SHIFT_003
 * 対象不在(schedule/request)  404 SHIFT_001             404 SHIFT_001         404 SHIFT_003          404 SHIFT_003
 * 親だけ不在(論理削除)        404 SHIFT_001             404 SHIFT_001         404 SHIFT_003          404 SHIFT_003
 *                             (SYSTEM_ADMIN・本人を含め全主体で同一。認可より前に親の生存を確認する)
 * DB 変更: 拒否・不在はすべて変更なし。成功のみ shift_requests の insert/update/論理削除。
 * </pre>
 * <p>一覧・サマリーの未公開（DRAFT・公開を経ない ARCHIVED）は、閲覧権限（{@code canView}。MANAGE_SHIFTS 無しの
 * DEPUTY_ADMIN は閲覧切替 ON のときだけ）の無い一般メンバーに不在と同じ 404 SHIFT_001（CMP-260905-1630）。
 * SUPPORTER・user_roles のみの管理者は状態に依らず 403。提出（POST）の未公開の扱いは書込系として今回の対象外。</p>
 * <p>他人分の更新・削除（CMP-261229-1304）: 他人の希望を管理者の形で閲覧できない人（一般メンバー・SUPPORTER・
 * 閲覧切替 OFF の MANAGE_SHIFTS 無し DEPUTY_ADMIN・user_roles のみの元管理者・他チーム・部外者・SYSTEM_ADMIN）は、
 * 親の公開状態に依らず不在と同一の 404 SHIFT_003。状態確認（409）・入力値の検証（400）・監査ログ・通知より前に決まる。
 * 403 COMMON_002 を残すのは閲覧切替 ON の MANAGE_SHIFTS 無し DEPUTY_ADMIN だけ（一覧で実在を知っている）。</p>
 * <h3>管理者入力（CMP-261204-2259）</h3>
 * <pre>
 * 主体＼EP                    管理者入力(POST /requests/admin-input)   他人分の更新(PATCH)・削除(DELETE)
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN  201                     200 / 204（管理者入力として扱う）
 * 同チーム一般メンバー・SUPPORTER  403 COMMON_002                    404 SHIFT_003（CMP-261229-1304）
 * MANAGE_SHIFTS 無しの DEPUTY_ADMIN  403 COMMON_002（閲覧切替に関わらず）  閲覧切替ON=403 COMMON_002・OFF=404 SHIFT_003
 * 部外者・他チームの ADMIN     404 SHIFT_001                          404 SHIFT_003
 * </pre>
 * <p>状態は COLLECTING・ADJUSTING だけ可（それ以外 409 SHIFT_012）・提出期限は問わない。対象メンバーがチームの
 * 現役メンバー（MEMBER 以上・SUPPORTER でない・ACTIVE）でなければ 400 SHIFT_050（存在オラクルにしない）。
 * 操作者が持ち主本人なら本人の経路（印を外す・COLLECTING かつ期限内のみ）。持ち主でない管理者の PATCH/DELETE は
 * 管理者入力の経路（印を付ける・監査ログ・本人へ通知）。監査ログは tx の外の本クラスが確定後に同期で書く
 * （tx 本体から auth ドメインの Repository へ到達させないため）。</p>
 *
 * <p>不在コードの揃え方（K5）: scheduleId 指定系は {@code SHIFT_001}、希望 ID 指定系は親が消えていても
 * 希望の不在コード {@code SHIFT_003}。解決（本クラス）と tx 内の読み直しは同じ経路を通るのでコードは常に一致する。
 * 本人の経路で是正前から親に依存しないものは無い（本人でも親が消えれば 404）ため、K1 の競合の対象外は無い。</p>
 */
@Service
@RequiredArgsConstructor
public class ShiftRequestFacade {

    private static final String TEAM = "TEAM";

    private final ShiftRequestService requestService;
    /** 管理者入力の tx 本体（CMP-261204-2259）。 */
    private final ShiftRequestAdminInputService adminInputService;
    private final ShiftManageAccessGate manageGate;
    private final RoleService roleService;
    /** 管理者入力の対象メンバーの適格性（MEMBER 以上・SUPPORTER でない）。CMP-261204-2259。 */
    private final AccessControlService accessControlService;
    /** 管理者入力の対象メンバーが ACTIVE か。CMP-261204-2259。 */
    private final UserStatusLookupService userStatusLookupService;
    /** 管理者入力の監査ログ（誰がいつ誰の希望を変えたか）。CMP-261204-2259。 */
    private final AuditLogService auditLogService;

    /**
     * スケジュールのシフト希望一覧を取得する（他メンバー分を含むため管理者の形のみ。閲覧扱い: ADMIN・MANAGE_SHIFTS 付き
     * DEPUTY_ADMIN、閲覧切替 ON の DEPUTY_ADMIN）。
     *
     * @param scheduleId スケジュールID
     * @param userId     操作者ユーザーID
     * @return シフト希望一覧
     */
    public List<ShiftRequestResponse> listRequests(Long scheduleId, Long userId) {
        ShiftScheduleScope scope = requestService.resolveScheduleScope(scheduleId);
        // CMP-260905-1630: 閲覧権限の無い一般メンバーには、未公開シフト表を不在と同じ 404 で隠してから閲覧ゲートを掛ける。
        // 秘匿ゲートで評価した閲覧権限を後段へ渡し、canView を 2 回評価しない。
        ShiftManageAccessGate.ViewAccess access =
                manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        manageGate.requireViewOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access);
        return requestService.listRequests(scheduleId);
    }

    /**
     * シフト希望を提出する（当該チームの在籍メンバー、SUPPORTER 不可）。
     *
     * @param req    提出リクエスト
     * @param userId ユーザーID
     * @return 提出されたシフト希望
     */
    public ShiftRequestResponse submitRequest(CreateShiftRequestRequest req, Long userId) {
        ShiftScheduleScope scope = requestService.resolveScheduleScope(req.getScheduleId());
        // 越境は不在と同一の SHIFT_001。user_roles のみの ADMIN は許可せず 403。
        manageGate.requireMemberOrConceal(userId, scope.teamId(),
                ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, true);
        return requestService.submitRequest(req, userId);
    }

    /**
     * シフト管理者がメンバーのシフト希望を新規入力する（CMP-261204-2259。ADMIN／MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param req    入力リクエスト（対象メンバーの userId を含む）
     * @param userId 操作者（シフト管理者）
     * @return 入力されたシフト希望（管理者入力の印付き）
     */
    public ShiftRequestResponse submitAdminInput(AdminShiftRequestInputRequest req, Long userId) {
        ShiftScheduleScope scope = requestService.resolveScheduleScope(req.getScheduleId());
        // 越境は不在と同一の SHIFT_001、所属者の権限不足（一般メンバー・SUPPORTER・MANAGE_SHIFTS 無しの副管理者）は 403。
        manageGate.requireManageOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        requireRequestTargetMember(req.getUserId(), scope.teamId());
        ShiftRequestAdminInputService.AdminInputResult result = adminInputService.create(req, userId);
        recordAdminInputAudit(AuditEventType.SHIFT_REQUEST_ADMIN_CREATED, userId, result);
        return result.response();
    }

    /**
     * シフト希望を更新する（提出者本人、または当該チームの ADMIN／MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     * 持ち主でない管理者の更新は管理者入力として扱う（CMP-261204-2259）。
     *
     * @param requestId 希望ID
     * @param req       更新リクエスト
     * @param userId    ユーザーID
     * @return 更新されたシフト希望
     */
    public ShiftRequestResponse updateRequest(Long requestId, UpdateShiftRequestRequest req, Long userId) {
        ShiftRequestService.RequestScope scope = requestService.resolveRequestScope(requestId);
        manageGate.requireOwnerOrManageOrConceal(userId, scope.teamId(), scope.ownerUserId(),
                ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        if (isOwnerPath(userId, scope)) {
            return requestService.updateRequest(requestId, req);
        }
        ShiftRequestAdminInputService.AdminInputResult result = adminInputService.update(requestId, req, userId);
        recordAdminInputAudit(AuditEventType.SHIFT_REQUEST_ADMIN_UPDATED, userId, result);
        return result.response();
    }

    /**
     * シフト希望を削除する（提出者本人、または当該チームの ADMIN／MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     * 持ち主でない管理者の削除は管理者入力として扱う（CMP-261204-2259。COLLECTING・ADJUSTING のみ）。
     *
     * @param requestId 希望ID
     * @param userId    操作者ユーザーID
     */
    public void deleteRequest(Long requestId, Long userId) {
        ShiftRequestService.RequestScope scope = requestService.resolveRequestScope(requestId);
        manageGate.requireOwnerOrManageOrConceal(userId, scope.teamId(), scope.ownerUserId(),
                ShiftErrorCode.SHIFT_REQUEST_NOT_FOUND);
        if (isOwnerPath(userId, scope)) {
            requestService.deleteRequest(requestId);
            return;
        }
        ShiftRequestAdminInputService.AdminInputResult result = adminInputService.delete(requestId, userId);
        recordAdminInputAudit(AuditEventType.SHIFT_REQUEST_ADMIN_DELETED, userId, result);
    }

    /**
     * 本人の経路か。認可（{@code requireOwnerOrManageOrConceal}）を通った後に呼ぶ。持ち主本人は本人として扱い
     * （管理者を兼ねていても自分の希望は本人入力）、それ以外は管理操作の権限で通った管理者入力。
     */
    private static boolean isOwnerPath(Long userId, ShiftRequestService.RequestScope scope) {
        return scope.ownerUserId() != null && Objects.equals(scope.ownerUserId(), userId);
    }

    /**
     * 管理者入力の対象メンバーが、シフト表のチームの現役メンバー（MEMBER 以上・SUPPORTER でない・ACTIVE）か。
     * 他チーム・非所属・不在のユーザーは同一の 400 {@code SHIFT_050}（ユーザー ID の存在オラクルにしない）。
     */
    private void requireRequestTargetMember(Long targetUserId, Long teamId) {
        if (targetUserId == null
                || !accessControlService.isRegularMemberOrAbove(targetUserId, teamId, TEAM)
                || !userStatusLookupService.isActive(targetUserId)) {
            throw new BusinessException(ShiftErrorCode.REQUEST_TARGET_NOT_TEAM_MEMBER);
        }
    }

    /** 管理者入力の監査ログ（操作者・対象メンバー・チーム・希望・変更前後）。確定後に同期で書く。 */
    private void recordAdminInputAudit(AuditEventType type, Long adminUserId,
                                       ShiftRequestAdminInputService.AdminInputResult result) {
        String metadata = "{\"request_id\":" + result.requestId()
                + ",\"schedule_id\":" + result.scheduleId()
                + ",\"slot_id\":" + result.slotId()
                + ",\"slot_date\":" + jsonString(result.slotDate() == null ? null : result.slotDate().toString())
                + ",\"before_preference\":" + jsonString(result.beforePreference())
                + ",\"after_preference\":" + jsonString(result.afterPreference()) + "}";
        auditLogService.recordSync(type.name(), adminUserId, result.targetUserId(), result.teamId(), null,
                null, null, null, metadata);
    }

    /** 列挙名・日付だけを入れる（利用者の自由入力は入れない）ので、引用符で囲むだけでよい。 */
    private static String jsonString(String value) {
        return value == null ? "null" : "\"" + value + "\"";
    }

    /**
     * シフト希望提出サマリーを取得する（閲覧扱い: ADMIN・MANAGE_SHIFTS 付き DEPUTY_ADMIN、閲覧切替 ON の DEPUTY_ADMIN）。
     *
     * @param scheduleId スケジュールID
     * @param userId     操作者ユーザーID
     * @return 提出サマリー
     */
    public ShiftRequestSummaryResponse getRequestSummary(Long scheduleId, Long userId) {
        ShiftScheduleScope scope = requestService.resolveScheduleScope(scheduleId);
        // CMP-260905-1630: 一覧と同じく、未公開の秘匿を閲覧ゲートより先に行う。
        ShiftManageAccessGate.ViewAccess access =
                manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        manageGate.requireViewOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access);
        // 提出対象メンバーの列挙は role ドメインの窓口（RoleService）から tx の外で取得し、tx 本体へ引数で渡す。
        List<Long> memberCandidateIds = roleService.getMemberCandidateUserIdsByTeamId(scope.teamId());
        return requestService.getRequestSummary(scheduleId, memberCandidateIds);
    }
}
