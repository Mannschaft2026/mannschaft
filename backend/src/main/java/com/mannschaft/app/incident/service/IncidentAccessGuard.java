package com.mannschaft.app.incident.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.incident.IncidentActorRole;
import com.mannschaft.app.incident.IncidentErrorCode;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
import com.mannschaft.app.incident.service.IncidentService.IncidentResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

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

    /** 詳細の可視性。 */
    private enum DetailVisibility {
        /** 見られない（存在を秘匿する）。 */
        HIDDEN,
        /** 報告者・担当者として見られる。 */
        RELATED,
        /** スコープの管理者として見られる。 */
        ADMIN
    }

    /** ID 直指定の対象を閲覧できることを要求し、拒否時は存在を秘匿して 404 を返す。 */
    public boolean requireVisibleOrConceal(IncidentEntity incident, Long userId) {
        DetailVisibility visibility = resolveDetailVisibility(incident.getId(), incident.getReportedBy(),
                incident.getScopeId(), incident.getScopeType(), userId);
        if (visibility == DetailVisibility.HIDDEN) {
            throw concealed();
        }
        return visibility == DetailVisibility.ADMIN;
    }

    /** 応答の対象について、{@link #requireVisibleOrConceal} と同じ条件で詳細を見られるかを返す（例外にしない）。 */
    public boolean canViewDetail(IncidentResponse incident, Long userId) {
        return resolveDetailVisibility(incident.id(), incident.reportedBy(),
                incident.scopeId(), incident.scopeType(), userId) != DetailVisibility.HIDDEN;
    }

    /**
     * 候補のうち、{@link #requireVisibleOrConceal} と同じ条件でその件の詳細を今開ける人だけを、重複なく候補の順で返す
     * （通知の宛先の絞り込み用）。利用者が有効（未削除かつ ACTIVE）かは見ないので、呼び出し側で先に絞ること。
     */
    public List<Long> filterDetailViewers(IncidentEntity incident, Collection<Long> candidateUserIds) {
        return candidateUserIds.stream()
                .distinct()
                .filter(userId -> resolveDetailVisibility(incident.getId(), incident.getReportedBy(),
                        incident.getScopeId(), incident.getScopeType(), userId) != DetailVisibility.HIDDEN)
                .toList();
    }

    private DetailVisibility resolveDetailVisibility(
            Long incidentId, Long reportedBy, Long scopeId, String scopeType, Long userId) {
        // 在籍なし（SYSTEM_ADMIN・ロール残存の ADMIN を含む）も、上限を越える在籍者も、同じく見せない。
        if (!scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType)) {
            return DetailVisibility.HIDDEN;
        }
        if (accessControlService.isAdminOrAbove(userId, scopeId, scopeType)) {
            return DetailVisibility.ADMIN;
        }
        if (accessControlService.isSupporter(userId, scopeId, scopeType)) {
            return DetailVisibility.HIDDEN;
        }
        boolean isUserAssignee = assignmentRepository.existsByIncidentIdAndUserIdAndAssigneeType(
                incidentId, userId, USER_ASSIGNEE_TYPE);
        return userId.equals(reportedBy) || isUserAssignee ? DetailVisibility.RELATED : DetailVisibility.HIDDEN;
    }

    /** scope 指定一覧の可視性モードを返す。非所属（SYSTEM_ADMIN を含む）・SUPPORTER は 403 とする。 */
    public boolean requireListVisibility(Long userId, Long scopeId, String scopeType) {
        if (!scopeContentAccessGate.canAccessScopeContentWithoutExemption(userId, scopeId, scopeType)
                || accessControlService.isSupporter(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        return accessControlService.isAdminOrAbove(userId, scopeId, scopeType);
    }

    /**
     * 変更操作に対する操作者の立場を解決する。更新・状態変更の可否と、応答の {@code allowedTransitions} /
     * {@code canEdit} は、すべてこの結果から導く。
     *
     * <p>SYSTEM_ADMIN は特別扱いしない。所属していなければ書き込みは 404 になるため、閲覧（GET）の応答でも
     * 同じ「書き込みの資格」で判定する（{@code canAccessScopeContentWithoutExemption}）。</p>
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
