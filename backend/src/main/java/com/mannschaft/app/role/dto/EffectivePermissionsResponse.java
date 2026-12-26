package com.mannschaft.app.role.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

/**
 * 有効権限レスポンス。ロール由来 + 権限グループ由来の統合リスト。
 *
 * <p>{@code roleName} は「表示用の最強ロール」で、SYSTEM_ADMIN を最優先で返す。そのため
 * SYSTEM_ADMIN と対象スコープ ADMIN の兼任者は {@code roleName=SYSTEM_ADMIN} になり、これだけでは
 * 「対象スコープの ADMIN 割当があるか」を判定できない。{@code scopeAdmin} がその判定結果で、
 * {@code AccessControlService#isAdmin}（対象スコープの割当を直接確認）と同じ値を返す。
 * スコープ ADMIN 専用の画面・操作の出し分けには {@code roleName} ではなくこちらを使うこと。</p>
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
     * FE の {@code useRoleAccess().canManageScope} が管理者 UI の出し分けに使う（roleName は SYSTEM_ADMIN 優先のため判定に使えない）。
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
     * クイック確認（確認通知）を管理できるか（CMP-261020-1531。送信・宛先プレビューの門
     * {@code AccessControlService#hasAdminOrPermissionInScope(…, "SEND_NOTIFICATION")} と同じ値）。
     * ADMIN、または SEND_NOTIFICATION を持つ DEPUTY_ADMIN（既定付与を含む）のときだけ true。チームと組織の両方で返す。
     * チームの閲覧上限を越える応答では false。FE のクイック確認の導線（サイドバー・middleware・回覧板の案内）が
     * この値を優先して使う（BE の門と食い違わせないため、FE でロールから組み立てない）。
     */
    private final boolean canManageConfirmable;
}
