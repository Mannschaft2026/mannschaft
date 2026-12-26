package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 予約管理の<b>認可ゲート</b>（トランザクションの外。CMP-261225-0240）。
 *
 * <h2>方針（マスター裁定 2026-12-25）</h2>
 * <ul>
 *   <li>予約の管理操作（枠・テンプレ・ライン・メニュー・営業時間・予約不可枠・定期の予約不可枠・通知メールの宛先・
 *       臨時休業・予約とグループの承認／完了／ノーショー／管理者キャンセル／変更／管理メモ／リマインド・統計・
 *       キャンセル待ちの件数・予約設定の呼び方以外の項目）は、ADMIN と {@value #MANAGE_RESERVATIONS} を持つ DEPUTY_ADMIN だけに
 *       許可する。DEPUTY_ADMIN だというだけでは許可しない。権限を持つ DEPUTY_ADMIN は ADMIN とまったく同じ操作ができる（Q2）。</li>
 *   <li><b>在籍を要求する</b>（Q3）。ADMIN の判定（{@code AccessControlService#isAdmin}）は user_roles だけを見て在籍を問わないため、
 *       {@link ScopeContentAccessGate#filterActiveMemberKindMembers}（在籍中・MEMBER 種別・在籍のアーカイブなし・SUPPORTER 行なし・
 *       利用者が未削除かつ ACTIVE）を AND する。予約通知・テンプレ警告の宛先
 *       （{@link ScopeContentAccessGate#listActiveTeamAdminRecipients} に同じ権限名）と<b>同じ人</b>になる（AC-7）。</li>
 *   <li><b>SYSTEM_ADMIN を特別扱いしない</b>（docs/security/03_role_authority_model.md §3.6）。チームの ADMIN でも権限付きの
 *       DEPUTY_ADMIN でもない SYSTEM_ADMIN は、他の部外者と同じに拒否する。</li>
 * </ul>
 *
 * <h2>拒否</h2>
 * <p>{@code @PreAuthorize} の SpEL（{@code @reservationManageAccessGate.canManage(authentication, #teamId)}）は、偽なら
 * 403 {@code COMMON_002}。メソッド本体より前に評価されるので、権限のない人には対象 ID の存在に依らず同じ応答になる（AC-3）。
 * 本体の中で判定する箇所（予約設定の呼び方以外の項目）は {@link #requireManage} で同じ 403 にする。</p>
 *
 * <h2>トランザクションの外で使う（D-3T）</h2>
 * <p>{@code @Transactional} を付けない。tx 本体（予約・グループ・メニューの Service）から呼ばず、Controller・Facade・
 * WebSocket の判定（いずれも tx の外）で評価して、結果を引数で渡す。</p>
 */
@Component("reservationManageAccessGate")
@RequiredArgsConstructor
public class ReservationManageAccessGate {

    /** 予約管理の権限名（予約通知・テンプレ警告の宛先の権限名もこれに揃える）。 */
    public static final String MANAGE_RESERVATIONS = "MANAGE_RESERVATIONS";

    private static final String TEAM = "TEAM";

    private final AccessControlService accessControlService;

    /** 在籍の判定（宛先の選定と同じ正本）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * {@code @PreAuthorize} 用。未認証・数値でない名前は拒否する。
     *
     * @param authentication 現在の認証情報
     * @param teamId         チーム ID（パス変数）
     * @return 予約を管理できるなら true
     */
    public boolean canManage(Authentication authentication, Long teamId) {
        Long userId = resolveUserId(authentication);
        return userId != null && canManage(userId, teamId);
    }

    /**
     * ADMIN、または MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN で、かつチームに MEMBER 種別で在籍する有効な人か（例外を投げない）。
     *
     * @param userId 利用者 ID（null は拒否）
     * @param teamId チーム ID（null は拒否）
     * @return 予約を管理できるなら true
     */
    public boolean canManage(Long userId, Long teamId) {
        if (userId == null || teamId == null) {
            return false;
        }
        return accessControlService.hasAdminOrPermissionInScope(userId, teamId, TEAM, MANAGE_RESERVATIONS)
                && scopeContentAccessGate.filterActiveMemberKindMembers(teamId, List.of(userId)).contains(userId);
    }

    /**
     * {@code PATCH /reservation-settings} の呼び方の腕（Q1）の {@code @PreAuthorize} 用。在籍中の ADMIN / DEPUTY_ADMIN だけを許可する
     * （DEPUTY_ADMIN は MANAGE_RESERVATIONS を問わない）。在籍の判定は {@link #canManage(Long, Long)} と同じ
     * {@link ScopeContentAccessGate#filterActiveMemberKindMembers}（Q3: 在籍を失ってロールだけ残った人は管理者として扱わない。
     * CMP-261225-0240 検分指摘 2）。SYSTEM_ADMIN を特別扱いしない。未認証・数値でない名前は拒否する。
     *
     * @param authentication 現在の認証情報
     * @param teamId         チーム ID（パス変数）
     * @return 呼び方を変えられるなら true
     */
    public boolean canEditResourceName(Authentication authentication, Long teamId) {
        Long userId = resolveUserId(authentication);
        if (userId == null || teamId == null) {
            return false;
        }
        return accessControlService.isAdminOrAbove(userId, teamId, TEAM)
                && scopeContentAccessGate.filterActiveMemberKindMembers(teamId, List.of(userId)).contains(userId);
    }

    /**
     * 予約管理の認可。許可されなければ 403 {@code COMMON_002}。
     *
     * @param userId 利用者 ID
     * @param teamId チーム ID
     */
    public void requireManage(Long userId, Long teamId) {
        if (!canManage(userId, teamId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    private static Long resolveUserId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        try {
            return Long.parseLong(authentication.getName());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
