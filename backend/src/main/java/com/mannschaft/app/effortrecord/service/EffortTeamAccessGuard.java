package com.mannschaft.app.effortrecord.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * F06.4.1 チーム側の認可（親設計 §5「Policy→AccessControlService で所属・既存テンプレート管理権限を確認し、
 * 他ドメイン Repository を呼ばない」）。
 *
 * <p>判定は team_id だけで行い、親組織の有無・一致は使わない（2026-11-18 マスター裁定）。
 * SYSTEM_ADMIN もチームの所属・管理権限をバイパスしない（{@link AccessControlService} の該当判定は昇格しない）。
 * 拒否はいずれも {@code COMMON_002}（403）。</p>
 *
 * <p>CMP-261124-0159（F00 §20.5.1）: チームの中身（共有投影・定義の snapshot）を返す読み取りは共通の門
 * {@link ScopeContentAccessGate#checkScopeContentAccess}（{@link #requireContentAccess}。非公開チームでは正式メンバー以上）、
 * 中身を返さない書き込みは {@link ScopeContentAccessGate#checkMembershipForWrite}（{@link #requireMember}。判定は従来の
 * 所属検証と同一）に書き分ける。拒否はどちらも従来と同一の 403（COMMON_002）。</p>
 */
@Component
@RequiredArgsConstructor
public class EffortTeamAccessGuard {

    private static final String TEAM = "TEAM";

    private final AccessControlService accessControl;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** チームに現在所属していることを要求する（中身を返さない書き込み用。脱退済み・非所属は 403）。 */
    public void requireMember(Long userId, Long teamId) {
        scopeContentAccessGate.checkMembershipForWrite(userId, teamId, TEAM);
    }

    /**
     * チームの中身を読めることを要求する（共有投影・定義の snapshot を返す経路用。CMP-261124-0159）。
     * 非公開チームでは正式メンバー以上だけ。上限を越える在籍者・非所属は 403（COMMON_002）。
     */
    public void requireContentAccess(Long userId, Long teamId) {
        scopeContentAccessGate.checkScopeContentAccess(userId, teamId, TEAM);
    }

    /** 既存の TEAM テンプレート管理権限（ADMIN・DEPUTY_ADMIN）を要求する（MEMBER・非所属は 403）。 */
    public void requireTemplateManager(Long userId, Long teamId) {
        accessControl.checkAdminOrAbove(userId, teamId, TEAM);
    }

    /**
     * 読み取り（テンプレートの指標設定の取得）用の {@link #requireTemplateManager}（CMP-261124-0159 PR-ALIC-BE。F00 §20.2 規則 9）。
     *
     * <p>{@code checkAdminOrAbove} は {@code user_roles} だけを見るため、非公開チームで在籍を失ってロールだけが残った元管理者にも
     * テンプレートの定義を返していた。親チーム上限（区分 (b)。docs/security/03 §3.6 により SYSTEM_ADMIN も免除しない）を
     * テンプレートの検索より前に AND し、越える人は部外者と同じ 403（COMMON_002。テンプレートの実在で応答を変えない）。
     * 更新は {@link #requireTemplateManager}（書き込みの管理者判定は従来どおり）。</p>
     */
    public void requireTemplateManagerForRead(Long userId, Long teamId) {
        accessControl.checkAdminOrAbove(userId, teamId, TEAM);
        if (scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, TEAM)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
