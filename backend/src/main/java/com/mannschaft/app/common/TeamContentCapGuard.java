package com.mannschaft.app.common;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 管理者専用の読み取り経路に親チーム上限を AND する薄い部品（CMP-261124-0159 PR-W4・F00 §20.4 AC-0159-94）。
 *
 * <p>管理者専用の読み取りは {@code checkAdminOrAbove}（{@code user_roles} のロールだけで判定）で守られており、
 * 在籍を失って ADMIN / DEPUTY_ADMIN のロールだけが残った者でも、非公開チーム（{@code MEMBERS_AND_ABOVE}）の
 * 財務情報まで読めてしまう。本部品は {@link ScopeContentAccessGate#isBeyondTeamContentCap} を使い、その経路にも
 * 上限を AND する。公開側のチームでは何もしない（結果は従来と同一）。</p>
 *
 * <p>呼び出し側は先に従来の管理者判定を通し、その後に本部品を呼ぶ（SYSTEM_ADMIN など従来の成否は変えない。
 * 従来拒否される者は従来の拒否が先に返り、従来許可される者のうち上限を越えるものだけが新たに拒否される）。
 * 拒否は呼び出し側の従来の拒否と同一応答になるよう、既定は 403 {@code COMMON_002}、経路固有の拒否コードがあるときは
 * それを渡す。トランザクションは開かない（門と同じ読み取り専用の認可部品）。</p>
 */
@Component
@RequiredArgsConstructor
public class TeamContentCapGuard {

    private static final String TEAM = "TEAM";

    private final ScopeContentAccessGate scopeContentAccessGate;

    /** 親チーム上限を越えていれば 403 {@code COMMON_002}（{@code checkMembership} の非所属拒否と同一）。 */
    public void requireWithinCap(Long userId, Long teamId) {
        requireWithinCap(userId, teamId, CommonErrorCode.COMMON_002);
    }

    /** 親チーム上限を越えていれば指定のエラーコードで拒否する（経路固有の拒否応答に揃えるとき）。 */
    public void requireWithinCap(Long userId, Long teamId, ErrorCode deniedCode) {
        if (scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM)) {
            throw new BusinessException(deniedCode);
        }
    }
}
