package com.mannschaft.app.role.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * 有効権限レスポンス。ロール由来 + 権限グループ由来の統合リスト。
 *
 * <p>{@code roleName} は「表示用の最強ロール」で、対象スコープの権限ロール（user_roles）と所属ロール（memberships）のうち
 * 最も強いもの。SYSTEM_ADMIN はスコープのロールに含めないため返さない（所属の無い SYSTEM_ADMIN は {@code null}）。
 * {@code scopeAdmin} は対象スコープの ADMIN 割当があるかを直接確認した結果で、
 * {@code AccessControlService#isAdmin} と同じ値を返す。
 * スコープ ADMIN 専用の画面・操作の出し分けにはこちらを使う。</p>
 *
 * <p>権限グループの操作（作成・更新・複製・削除・割当）の可否は {@code canGrantAdminOnlyPermissions} で別に返す（SYSTEM_ADMIN 兼任者は不可）。</p>
 */
@Getter
@RequiredArgsConstructor
public class EffectivePermissionsResponse {

    private final String roleName;
    private final List<String> permissions;
    /** 対象スコープの ADMIN 割当があるか（SYSTEM_ADMIN の有無とは独立）。 */
    private final boolean scopeAdmin;
    /**
     * 権限グループの作成・更新・複製・削除・割当ができるか（CMP-261211-1354 以降は権限名を問わない。名前は互換のため維持）。
     * {@code AccessControlService#checkScopeAdminOnly} が通る条件（スコープ ADMIN 本人で、SYSTEM_ADMIN でない）と同じ。
     * SYSTEM_ADMIN とスコープ ADMIN の兼任者は {@code scopeAdmin=true} でもここが false（付与・剥奪とも 403）。
     */
    private final boolean canGrantAdminOnlyPermissions;

    /** 対象スコープの ADMIN、または MANAGE_VOTES を持つ DEPUTY_ADMIN が投票を作成できるか。 */
    private final boolean canCreateVoteSession;

    /**
     * 対象スコープの ADMIN または DEPUTY_ADMIN か（{@code AccessControlService#isAdminOrAbove} の結果）。
     * SYSTEM_ADMIN 単独（対象スコープの割当なし）は false、SYSTEM_ADMIN とスコープ ADMIN/DEPUTY_ADMIN の兼任は true。
     * FE の {@code useRoleAccess().canManageScope} が管理者 UI の出し分けに使う。
     */
    private final boolean scopeAdminOrDeputy;

    /**
     * 予約を管理できるか（CMP-261225-0240。{@code ReservationManageAccessGate#canManage} と同じ値）。
     * ADMIN、または権限グループで MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN で、かつ在籍中の会員種別のときだけ true。
     * 在籍を失ってロールだけ残った ADMIN は false。予約はチームの機能なので、組織の応答では常に false。
     * FE の予約管理 UI の出し分けに使う（BE の門と食い違わせないため、FE でロールから組み立てない）。
     */
    private final boolean canManageReservations;

    /**
     * 募集（札）とテンプレートを管理できるか（CMP-261217-1436。{@code RecruitmentManageAccessGate#canManage} と同じ値）。
     * ADMIN、または権限グループで MANAGE_RECRUITMENTS を持つ DEPUTY_ADMIN で、かつ在籍中のときだけ true（チーム・組織とも）。
     * 在籍を失ってロールだけ残った ADMIN・非所属の SYSTEM_ADMIN は false。FE の募集管理 UI の出し分けに使う
     * （BE の門と食い違わせないため、FE でロールから組み立てない）。
     */
    private final boolean canManageRecruitments;

    /**
     * クイック確認（確認通知）を管理できるか（CMP-261020-1531。送信・宛先プレビューの門
     * {@code AccessControlService#hasAdminOrPermissionInScope(…, "SEND_NOTIFICATION")} と同じ値）。
     * ADMIN、または SEND_NOTIFICATION を持つ DEPUTY_ADMIN（既定付与を含む）のときだけ true。チームと組織の両方で返す。
     * チームの閲覧上限を越える応答では false。FE のクイック確認の導線（サイドバー・middleware・回覧板の案内）が
     * この値を優先して使う（BE の門と食い違わせないため、FE でロールから組み立てない）。
     */
    private final boolean canManageConfirmable;
}
