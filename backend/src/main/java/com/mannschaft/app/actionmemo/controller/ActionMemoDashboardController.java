package com.mannschaft.app.actionmemo.controller;

import com.mannschaft.app.actionmemo.dto.ActionMemoListResponse;
import com.mannschaft.app.actionmemo.service.ActionMemoAdminService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.AuthorizedInService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * F02.5 Phase 4-β 管理職向け行動メモダッシュボードコントローラー。
 *
 * <p>チームの ADMIN または DEPUTY_ADMIN のみアクセス可能。
 * 対象メンバーが投稿した WORK カテゴリのメモ一覧を返す。</p>
 *
 * <p><b>認可根拠（{@link AuthorizedInService}）</b>:
 * {@code ActionMemoAdminService#listTeamMemberMemos}（ActionMemoAdminService.java:133）が
 * 冒頭で「呼び出し者がパスの {@code teamId} の ADMIN / DEPUTY_ADMIN であること」を要求する
 * （ActionMemoAdminService.java:136）。権限がなければ 403。
 * 取得クエリは {@code postedTeamId = teamId} を必須条件に含むため
 * （ActionMemoAdminService.java:141）、管理者が閲覧できるのは
 * <b>自チームへ投稿されたメモに限られ</b>、対象メンバーの個人メモ（未投稿・PRIVATE）は返らない。
 * この判定は認可番人の白名簿クラス経由ではないため監査済マーカーで明示承認する。
 * 回帰は {@code ActionMemoScopeContractIT} で固定する。</p>
 */
@RestController
@RequestMapping("/api/v1/teams/{teamId}/members/{memberId}/action-memos")
@Tag(name = "行動メモ管理職ダッシュボード", description = "F02.5 Phase 4-β 管理職向けメモ閲覧 API")
@RequiredArgsConstructor
public class ActionMemoDashboardController {

    private final ActionMemoAdminService actionMemoAdminService;

    /**
     * チームメンバーの WORK メモ一覧を取得する（カーソルページネーション）。
     *
     * <p>認可: 呼び出し者が teamId の ADMIN または DEPUTY_ADMIN であること。
     * フィルタ: category=WORK AND postedTeamId=teamId AND userId=memberId。</p>
     *
     * @param teamId   チーム ID
     * @param memberId 対象メンバーのユーザー ID
     * @param cursor   前回最後のメモ ID（カーソル）
     * @param limit    取得件数（デフォルト 50、最大 200）
     */
    @GetMapping
    // CMP-261124-0159 PR-Z4: 非公開チームでは在籍を失ってロールだけが残った元管理者・サポーター等を部外者と同一の 403 にする
    // （親チーム上限だけを AND。管理職の判定と ACTION_MEMO_024 は従来どおり Service が行う。公開側のチームでは応答を変えない）。
    // 構築子の署名が凍結されている Service に門を足さずに上限を AND する。Service の管理職の判定は user_roles の行の有無だけを見るため、
    // 利用停止・論理削除済みのアカウントも入口で拒否する（isActiveAccount）
    @org.springframework.security.access.prepost.PreAuthorize("@accessGuard.withinTeamContentCapForRead(authentication, #teamId) and @accessGuard.isActiveAccount(authentication)")
    @Operation(summary = "チームメンバーの WORK メモ一覧取得（管理職向け）")
    @AuthorizedInService
    public ResponseEntity<ActionMemoListResponse> listMemberMemos(
            @PathVariable Long teamId,
            @PathVariable Long memberId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        Long cursorId = cursor != null ? parseCursor(cursor) : null;
        ActionMemoListResponse response = actionMemoAdminService.listTeamMemberMemos(
                teamId, memberId, SecurityUtils.getCurrentUserId(), cursorId, limit != null ? limit : 50);
        return ResponseEntity.ok(response);
    }

    private Long parseCursor(String cursor) {
        try {
            return Long.parseLong(cursor);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
