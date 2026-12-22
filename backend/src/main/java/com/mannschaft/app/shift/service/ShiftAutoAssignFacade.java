package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.dto.AssignmentRunResponse;
import com.mannschaft.app.shift.dto.AutoAssignRequest;
import com.mannschaft.app.shift.dto.ConfirmAutoAssignRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * シフト自動割当の <b>認可ファサード</b>（トランザクションの外）。
 *
 * <p>CMP-260923-0954 W2: 認可を {@code @Transactional} の外へ出す。本クラスは {@code @Transactional} を
 * <b>付けない</b>（クラスにもメソッドにも）。流れは「{@link ShiftAutoAssignService} の readOnly な scope 解決
 * （ロックなし・自ドメインのみ）→ 認可 → {@link ShiftAutoAssignService} の tx（中でスケジュール行を
 * {@code FOR UPDATE} して読み直す）」。これにより {@code FOR UPDATE} は認可の<b>後</b>になり、部外者の
 * リクエストが他チームの行ロックを取ることがない（K6）。Controller は本クラスだけを呼ぶ。
 * 名前を {@code *AccessService} / {@code *AccessGate} にしないのは、呼んだだけで認可シグナル扱いになり
 * 本クラス内の認可漏れを AuthzControllerGuard が見逃すのを避けるため。</p>
 *
 * <h3>認可表（許可主体は維持、親不在を入力runの不在へ統一・CMP-260903-0657）</h3>
 * <pre>
 * 主体＼EP                    実行/確定/破棄(schedule)   履歴一覧(schedule)  詳細・目視確認(runId)
 * 部外者(非メンバー)          404 SHIFT_001/SHIFT_024*   404 SHIFT_001       404 SHIFT_024
 * 同チーム一般メンバー        実行 403 COMMON_002／確定・破棄 404 SHIFT_024(run の実在を隠す)  403 COMMON_002（未公開は 404 SHIFT_001）  404 SHIFT_024(同チームでも隠す)
 * ADMIN／MANAGE_SHIFTS 付き DEPUTY_ADMIN  200/201/204(状態次第)  200  200(状態次第)
 * MANAGE_SHIFTS 無しの DEPUTY_ADMIN  実行 403／確定・破棄 404 SHIFT_024  403 COMMON_002（切替 OFF なら未公開は 404 SHIFT_001）  404 SHIFT_024（閲覧切替でも操作・履歴は広がらない）
 * SYSTEM_ADMIN(チームロール無し)  部外者と同じ（CMP-261125-2114: SYSTEM_ADMIN を特別扱いしない）
 * user_roles のみの ADMIN     403 COMMON_002／確定・破棄 404 SHIFT_024  403 COMMON_002  404 SHIFT_024（在籍を要求。CMP-261125-2114）
 * 他チームの ADMIN            404 SHIFT_001/SHIFT_024*   404 SHIFT_001       404 SHIFT_024
 * 対象不在                    404 SHIFT_001/SHIFT_024*   404 SHIFT_001       404 SHIFT_024
 * 親だけ不在(スケジュール)    404 SHIFT_001/SHIFT_024*   404 SHIFT_001       404 SHIFT_024
 * *実行(schedule): 越境・不在とも SHIFT_001。確定・破棄(run): run 不在・パスのスケジュールと不一致・越境は
 *  SHIFT_024、スケジュールだけ不在の場合も同じ SHIFT_024。
 * DB 変更: 拒否・不在はすべて変更なし（run 行・割当行・スロット行とも不変）。
 * </pre>
 */
@Service
@RequiredArgsConstructor
public class ShiftAutoAssignFacade {

    private final ShiftAutoAssignService autoAssignService;
    private final ShiftManageAccessGate manageGate;

    /**
     * 自動割当を実行する（スケジュール実体から解決したチームの ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN のみ）。
     *
     * @param scheduleId  スケジュール ID
     * @param request     自動割当リクエスト
     * @param triggeredBy 実行者ユーザー ID
     * @return 実行ログレスポンス
     */
    public AssignmentRunResponse runAutoAssign(Long scheduleId, AutoAssignRequest request, Long triggeredBy) {
        ShiftScheduleScope scope = autoAssignService.resolveScheduleScope(scheduleId);
        // 越境は兄弟（ShiftScheduleService）と同じく不在（SHIFT_SCHEDULE_NOT_FOUND）と同一応答へ畳む。
        manageGate.requireManageOrConceal(triggeredBy, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        return autoAssignService.runAutoAssign(scheduleId, request, triggeredBy);
    }

    /**
     * 自動割当提案を確定する（run 実体由来のチームの ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN のみ）。
     *
     * @param scheduleId スケジュール ID
     * @param request    確定リクエスト
     * @param userId     操作者ユーザー ID
     */
    public void confirmAutoAssign(Long scheduleId, ConfirmAutoAssignRequest request, Long userId) {
        requireRunAdminConcealed(request.runId(), scheduleId, userId);
        autoAssignService.confirmAutoAssign(scheduleId, request);
    }

    /**
     * 自動割当提案を破棄する（run 実体由来のチームの ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN のみ）。
     *
     * @param scheduleId スケジュール ID
     * @param runId      実行ログ ID
     * @param userId     操作者ユーザー ID
     */
    public void revokeAutoAssign(Long scheduleId, Long runId, Long userId) {
        requireRunAdminConcealed(runId, scheduleId, userId);
        autoAssignService.revokeAutoAssign(scheduleId, runId);
    }

    /**
     * 自動割当実行履歴一覧を取得する（管理者専用の運用情報。ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN 粒度）。
     *
     * @param scheduleId スケジュール ID
     * @param userId     操作者ユーザー ID
     * @return 実行ログ一覧
     */
    public List<AssignmentRunResponse> getAssignmentRuns(Long scheduleId, Long userId) {
        ShiftScheduleScope scope = autoAssignService.resolveScheduleScope(scheduleId);
        // CMP-260905-1630: 管理者専用でも、未公開への 403 と不在の 404 が割れると実在を読める。閲覧権限の無い
        // 一般メンバーには未公開を不在と同じ 404 で隠してから管理者ゲートを掛ける（閲覧切替 ON の DEPUTY は 403 のまま）。
        // 秘匿ゲートで評価した結果（canManage を含む）を後段へ渡し、同じ判定を 2 回評価しない。
        ShiftManageAccessGate.ViewAccess access =
                manageGate.concealHiddenFromNonViewer(userId, scope, ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND);
        manageGate.requireManageOrConceal(userId, scope.teamId(), ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND, access);
        return autoAssignService.getAssignmentRuns(scheduleId);
    }

    /**
     * 自動割当実行ログ詳細を取得する（run 実体由来のチームの ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN のみ）。
     *
     * @param runId  実行ログ ID
     * @param userId 操作者ユーザー ID
     * @return 実行ログ詳細
     */
    public AssignmentRunResponse getAssignmentRunDetail(Long runId, Long userId) {
        requireRunAdminConcealed(runId, null, userId);
        return autoAssignService.getAssignmentRunDetail(runId);
    }

    /**
     * 目視確認を完了させる（確定と同一粒度。run 実体由来のチームの ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN）。
     *
     * @param runId  実行ログ ID
     * @param note   確認備考
     * @param userId 確認者ユーザー ID
     */
    public void confirmVisualReview(Long runId, String note, Long userId) {
        requireRunAdminConcealed(runId, null, userId);
        autoAssignService.confirmVisualReview(runId, note, userId);
    }

    /**
     * run 実体由来の管理者認可（<b>存在秘匿版</b>）。権限が無い場合も 403 ではなく
     * {@code ASSIGNMENT_RUN_NOT_FOUND}（404）を返す。
     *
     * <p>run 系（確定・破棄・詳細・目視確認）は、同チームの管理権限が無い人にも run の実在を読ませない
     * （実在 runId が 403、不在が 404 に割れると存在オラクルになる）ので、権限不足を 403 で返す判定は使わず、
     * {@code canManage}（ADMIN と MANAGE_SHIFTS を持つ DEPUTY_ADMIN）の真偽だけで 404 に統一する。
     * run の解決（不在・パスのスケジュールと不一致は 404）の<b>後</b>に判定するが、どちらも同一コードなので応答は割れない。</p>
     *
     * @param scheduleId パスのスケジュール ID（{@code /assignment-runs/{runId}} 系のようにパスに無ければ null）
     */
    private void requireRunAdminConcealed(Long runId, Long scheduleId, Long userId) {
        Long teamId = autoAssignService.resolveRunTeamId(runId, scheduleId);
        if (!manageGate.canManage(userId, teamId)) {
            throw new BusinessException(ShiftErrorCode.ASSIGNMENT_RUN_NOT_FOUND);
        }
    }
}
