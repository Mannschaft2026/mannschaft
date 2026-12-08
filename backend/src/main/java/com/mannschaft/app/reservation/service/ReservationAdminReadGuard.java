package com.mannschaft.app.reservation.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.security.AccessGuard;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/**
 * 予約の管理者向け読み取り経路の {@code @PreAuthorize} 用ガード（CMP-261124-0159 PR-W2・F00 §20.4 AC-0159-94）。
 *
 * <p>従来の {@code @accessGuard.isScopeAdmin}（SYSTEM_ADMIN またはスコープの ADMIN / DEPUTY_ADMIN）に、
 * 親チーム上限を AND する。在籍を失って {@code user_roles} に ADMIN だけ残った者は、非公開チーム
 * （{@code MEMBERS_AND_ABOVE}）の予約・臨時休業・枠テンプレート等を読めない（拒否は従来の非管理者と同じ 403）。
 * SYSTEM_ADMIN の既存の許可は変えない（{@code isScopeAdmin} が先に真にしていた者だけを SYSTEM_ADMIN として残す）。
 * 公開側のチームでは上限は掛からず、結果は従来と同一。共通部品 {@code AccessGuard#isScopeAdmin} 自体の一元化は
 * 別 PR（PR-SA）で行うため、本クラスは担当経路での AND に留める。トランザクションは開かない。</p>
 */
@Component("reservationAdminReadGuard")
@RequiredArgsConstructor
public class ReservationAdminReadGuard {

    private static final String TEAM = "TEAM";

    private final AccessGuard accessGuard;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 管理者向け読み取りの可否。
     *
     * @param authentication 現在の認証情報
     * @param teamId         チーム ID
     * @return 従来の管理者判定が真で、かつ（SYSTEM_ADMIN か、親チーム上限の内側）なら true
     */
    public boolean canReadAsAdmin(Authentication authentication, Long teamId) {
        if (!accessGuard.isScopeAdmin(authentication, teamId, TEAM)) {
            return false;
        }
        Long userId = parseUserId(authentication);
        if (userId == null) {
            return false;
        }
        if (accessControlService.isSystemAdmin(userId)) {
            return true;
        }
        return !scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM);
    }

    private static Long parseUserId(Authentication authentication) {
        if (authentication == null || authentication.getName() == null) {
            return null;
        }
        try {
            return Long.valueOf(authentication.getName());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
