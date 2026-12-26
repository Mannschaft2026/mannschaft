package com.mannschaft.app.incident.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.incident.IncidentErrorCode;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * インシデント本体とコメントで共有する可視性判定。
 *
 * <p>SYSTEM_ADMIN は運用管理専用のため特別扱いしない。スコープの割当が無ければ部外者と同一の応答になる
 * （{@code docs/security/03_role_authority_model.md} §3.6）。</p>
 */
@Component
@RequiredArgsConstructor
public class IncidentAccessGuard {

    private static final String USER_ASSIGNEE_TYPE = "USER";

    private final AccessControlService accessControlService;
    private final IncidentAssignmentRepository assignmentRepository;
    /** 在籍確認は親チーム上限（非公開チームの中身は ADMIN/DEPUTY_ADMIN/MEMBER だけ。F00 §20）を含む共通の門を、SYSTEM_ADMIN の免除なしで通す。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** ID 直指定の対象を閲覧できることを要求し、拒否時は存在を秘匿して 404 を返す。 */
    public boolean requireVisibleOrConceal(IncidentEntity incident, Long userId) {
        // 在籍なし（SYSTEM_ADMIN・ロール残存の ADMIN を含む）も、上限を越える在籍者も、同じ 404 に畳む。
        if (!scopeContentAccessGate.canAccessScopeContentWithoutExemption(
                userId, incident.getScopeId(), incident.getScopeType())) {
            throw concealed();
        }
        if (accessControlService.isAdminOrAbove(userId, incident.getScopeId(), incident.getScopeType())) {
            return true;
        }
        if (accessControlService.isSupporter(userId, incident.getScopeId(), incident.getScopeType())) {
            throw concealed();
        }
        boolean isReporter = userId.equals(incident.getReportedBy());
        boolean isUserAssignee = assignmentRepository.existsByIncidentIdAndUserIdAndAssigneeType(
                incident.getId(), userId, USER_ASSIGNEE_TYPE);
        if (!isReporter && !isUserAssignee) {
            throw concealed();
        }
        return false;
    }

    /** scope 指定一覧の可視性モードを返す。非所属（SYSTEM_ADMIN を含む）・SUPPORTER は 403 とする。 */
    public boolean requireListVisibility(Long userId, Long scopeId, String scopeType) {
        if (!scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType)
                || accessControlService.isSupporter(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return accessControlService.isAdminOrAbove(userId, scopeId, scopeType);
    }

    private BusinessException concealed() {
        return new BusinessException(IncidentErrorCode.INCIDENT_002);
    }
}
