package com.mannschaft.app.role;

import com.mannschaft.app.common.ErrorCode;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * F01.2 ロール・権限管理機能のエラーコード定義。
 */
@Getter
@RequiredArgsConstructor
public enum RoleErrorCode implements ErrorCode {

    /** ロールが見つかりません（404） */
    ROLE_001("ROLE_001", "ロールが見つかりません", Severity.WARN),

    /** 招待トークンが無効または期限切れです（不在/失効を同一コードで畳む存在秘匿のため404） */
    ROLE_002("ROLE_002", "招待トークンが無効または期限切れです", Severity.WARN),

    /** 招待トークンの使用回数上限に達しています */
    ROLE_003("ROLE_003", "招待トークンの使用回数上限に達しています", Severity.WARN),

    /** 最後の管理者を除名・変更できません（状態競合のため409） */
    ROLE_004("ROLE_004", "最後の管理者を除名・変更できません", Severity.WARN),

    /** 上位ロールのユーザーをブロックできません（存在は隠さず権限拒否のため403） */
    ROLE_005("ROLE_005", "上位ロールのユーザーをブロックできません", Severity.WARN),

    /** 権限グループが見つかりません（404） */
    ROLE_006("ROLE_006", "権限グループが見つかりません", Severity.WARN),

    /** パーミッションが見つかりません（404） */
    ROLE_007("ROLE_007", "パーミッションが見つかりません", Severity.WARN),

    /** QRコードサイズが範囲外です（64〜1024px） */
    ROLE_008("ROLE_008", "QRコードサイズは64〜1024の範囲で指定してください", Severity.WARN),

    /**
     * 宛先不一致（F04.12 / F01.2 承諾型オファー）。
     * 他人宛ての招待・委譲オファーを第三者が承諾/辞退しようとした場合の 403（IDOR 防止）。
     * 発行時・承諾時に招待で付与できないロール（特権 ADMIN/DEPUTY_ADMIN は C-1、GUEST/SYSTEM_ADMIN は
     * CMP-261124-0157）を指定した場合の 422 にも流用する（設計書 §6・C-1・{@code InviteRolePolicy}）。
     */
    ROLE_009("ROLE_009", "この招待はあなた宛てではありません", Severity.WARN),

    /**
     * オーナー委譲 承諾フロー: 承諾者の 2FA 未設定（F01.2 承諾型化 / 2026-07-18）。
     * ADMIN 昇格には 2FA 必須（設計書 §承諾フロー step3・§6）。→ 422。
     */
    ROLE_010("ROLE_010", "管理者になるには2段階認証の設定が必要です", Severity.WARN),

    /**
     * オーナー委譲 打診: 同一スコープに有効な PENDING オファーが既存（重複打診防止）。→ 409。
     */
    ROLE_011("ROLE_011", "既に有効な委譲オファーが存在します", Severity.WARN),

    /**
     * オーナー委譲 承諾/辞退: オファーが PENDING でない・期限切れ・発行後に前提が崩れた（状態不整合）。→ 409。
     * 既存 {@code RoleService#transferOwnership} が投げる {@code ROLE_001}（発行者が既に非 ADMIN 等、
     * オファー発行後の状態変化）を承諾フロー文脈へ再マッピングする受け皿でもある（設計書 H-3 §3）。
     */
    ROLE_012("ROLE_012", "委譲オファーは既に処理済みか無効です", Severity.WARN),

    /**
     * オーナー委譲: オファー不在（スコープ不一致の BOLA 含む）・委譲対象が当該スコープ非所属。→ 404。
     */
    ROLE_013("ROLE_013", "対象が見つかりません", Severity.WARN),

    /**
     * オーナー委譲 打診: 委譲対象が不正（自分自身を対象に指定）。→ 422。
     */
    ROLE_014("ROLE_014", "自分自身への委譲はできません", Severity.WARN),

    /**
     * CMP-261001-0835: 応援者（SUPPORTER）の /me 自主退会ブロック。
     * SUPPORTER は memberships のみを持ち、専用のフォロー解除 API（{@code SupporterService#unfollow}）
     * から解除すべきであり、一般会員向け自主退会 API からは解除できない（→ 422）。
     */
    ROLE_015("ROLE_015", "応援（サポーター）の解除はフォロー解除から行ってください", Severity.WARN),

    /**
     * CMP-261107-1833 PR3: 再招待の依頼が無い。不在と他スコープの ID を同一コードに畳む（存在秘匿）。→ 404。
     */
    ROLE_016("ROLE_016", "再招待の依頼が見つかりません", Severity.WARN),

    /**
     * CMP-261107-1833 PR3: 再招待の依頼が既に対応済み（REISSUE_REQUESTED 以外の状態・競合の負け側）。→ 409。
     */
    ROLE_017("ROLE_017", "再招待の依頼は既に対応済みです", Severity.WARN),

    /**
     * CMP-261107-1833 PR3: 依頼者が参加できない状態（退会・停止などの非 ACTIVE、またはブロック中）。→ 409。
     */
    ROLE_018("ROLE_018", "依頼者が参加できない状態です", Severity.WARN),

    /**
     * CMP-261107-1833 PR3: 仮発行した招待の有効化に失敗した。保留は PENDING で、次の参照で EXPIRED になり再依頼できる。→ 500。
     */
    ROLE_019("ROLE_019", "招待の有効化に失敗しました", Severity.ERROR),

    /**
     * 陣 A4-7 T3a: 範囲外機能の閉鎖中に、権限グループが保存済みの範囲外の権限を要求から外して更新しようとした。→ 409・DB 不変。
     * 黙って再合成して 200 を返すと、外せたと誤認したまま開放後も権限が残るため拒否する。外すのは開放後に行う。
     */
    ROLE_020("ROLE_020", "現在提供していない機能の権限は、いまはグループから外せません", Severity.WARN),

    /**
     * CMP-261211-1354（マスター裁定 2026-12-15）: 権限グループの割当を 1 件でも持つメンバーの除名・ロール変更・ブロックは
     * スコープの ADMIN 本人だけ。ADMIN 以外（DEPUTY_ADMIN・SYSTEM_ADMIN 兼任者）が試みたとき。→ 403。
     * 他の権限不足（COMMON_002）と区別し、FE が理由（割当を持つメンバーは管理者だけが操作できる）を出せるようにする。
     */
    ROLE_021("ROLE_021", "権限グループの割当を持つメンバーの除名・ロール変更・ブロックは管理者だけが行えます", Severity.WARN),

    /**
     * CMP-261225-1332（マスター裁定 2026-12-25・規則 B）: ADMIN と、自分以外の DEPUTY_ADMIN の除名・降格（ロール変更・
     * 既存ロールの上書き付与）は、スコープの ADMIN だけ。DEPUTY_ADMIN が試みたとき。→ 403。
     * 対象とそのロールはメンバー一覧で見えるので、存在は隠さない（404 にしない）。ADMIN の人数を漏らさないよう、
     * 最後の管理者の判定（ROLE_004）より前に返す。割当を持つ対象は ROLE_021 を優先する。
     */
    ROLE_022("ROLE_022", "管理者・副管理者の除名・降格は、管理者だけが行えます", Severity.WARN);

    private final String code;
    private final String message;
    private final Severity severity;
}
