package com.mannschaft.app.incident.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.incident.IncidentActorRole;
import com.mannschaft.app.incident.IncidentErrorCode;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.Set;

/** インシデント本体とコメントで共有する可視性判定。 */
@Component
@RequiredArgsConstructor
public class IncidentAccessGuard {

    private static final String USER_ASSIGNEE_TYPE = "USER";

    private final AccessControlService accessControlService;
    private final IncidentAssignmentRepository assignmentRepository;
    /** 在籍確認は親チーム上限（非公開チームの中身は ADMIN/DEPUTY_ADMIN/MEMBER だけ。F00 §20）を含む共通の門を通す。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** ID 直指定の対象を閲覧できることを要求し、拒否時は存在を秘匿して 404 を返す。 */
    public boolean requireVisibleOrConceal(IncidentEntity incident, Long userId) {
        if (accessControlService.isSystemAdmin(userId)) {
            return true;
        }
        // SYSTEM_ADMIN 短絡（上）の後ろ。在籍なし・ロール残存の ADMIN も、上限を越える在籍者も、同じ 404 に畳む。
        if (!scopeContentAccessGate.canAccessScopeContent(userId, incident.getScopeId(), incident.getScopeType())) {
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

    /** scope 指定一覧の可視性モードを返す。非所属・SUPPORTER は 403 とする。 */
    public boolean requireListVisibility(Long userId, Long scopeId, String scopeType) {
        if (accessControlService.isSystemAdmin(userId)) {
            return true;
        }
        scopeContentAccessGate.checkScopeContentAccess(userId, scopeId, scopeType);
        if (accessControlService.isSupporter(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return accessControlService.isAdminOrAbove(userId, scopeId, scopeType);
    }

    /**
     * 変更操作に対する操作者の立場を解決する。更新・状態変更の可否と、応答の {@code allowedTransitions} /
     * {@code canEdit} は、すべてこの結果から導く。
     *
     * <p>{@link #requireVisibleOrConceal} と違い SYSTEM_ADMIN を特別扱いしない。所属していなければ
     * 書き込みは 404 になるため、閲覧（GET）の応答でも同じ「書き込みの資格」で判定する
     * （{@code canAccessScopeContentWithoutExemption}）。</p>
     */
    public IncidentActor resolveActor(IncidentEntity incident, Long userId) {
        Long scopeId = incident.getScopeId();
        String scopeType = incident.getScopeType();
        if (!scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType)) {
            return IncidentActor.OUTSIDER;
        }
        boolean isAdmin = scopeContentAccessGate.isScopeAdminOrAboveWithoutExemption(userId, scopeId, scopeType);
        boolean isReporter = userId.equals(incident.getReportedBy());
        boolean canEdit = isAdmin || isReporter;
        // SUPPORTER は詳細を閲覧できないため、報告者・担当者であっても状態は変えられない
        if (!isAdmin && scopeContentAccessGate.isScopeSupporter(userId, scopeId, scopeType)) {
            return new IncidentActor(true, Set.of(), canEdit);
        }
        Set<IncidentActorRole> roles = EnumSet.noneOf(IncidentActorRole.class);
        if (isAdmin) {
            roles.add(IncidentActorRole.ADMIN);
        }
        if (isReporter) {
            roles.add(IncidentActorRole.REPORTER);
        }
        if (assignmentRepository.existsByIncidentIdAndUserIdAndAssigneeType(
                incident.getId(), userId, USER_ASSIGNEE_TYPE)) {
            roles.add(IncidentActorRole.ASSIGNEE);
        }
        return new IncidentActor(true, roles, canEdit);
    }

    /**
     * 操作者の立場。
     *
     * @param belongs         インシデントのスコープに書き込みの資格を持って所属しているか
     * @param transitionRoles 状態変更に使える役割（空なら状態は変えられない）
     * @param canEdit         タイトル・説明・優先度を更新できるか
     */
    public record IncidentActor(boolean belongs, Set<IncidentActorRole> transitionRoles, boolean canEdit) {

        private static final IncidentActor OUTSIDER = new IncidentActor(false, Set.of(), false);
    }

    private BusinessException concealed() {
        return new BusinessException(IncidentErrorCode.INCIDENT_002);
    }
}
