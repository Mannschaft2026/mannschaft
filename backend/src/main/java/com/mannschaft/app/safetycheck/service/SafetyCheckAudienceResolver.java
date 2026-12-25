package com.mannschaft.app.safetycheck.service;

import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.role.service.RoleService;
import com.mannschaft.app.safetycheck.SafetyCheckScopeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 安否確認の対象者（＝実際に回答できる人）を決める唯一の窓口（CMP-261225-1334）。
 *
 * <p>分母（{@code totalTargetCount}）・未回答者・通知の宛先がそれぞれ別の数え方をすると、回答率が 100% を超える、
 * 回答できない人に催促が届く、といった食い違いになる。必ず本クラスを通すこと。</p>
 *
 * <p>対象者は次をすべて満たす人。</p>
 * <ul>
 *   <li>スコープの母集団（{@link RoleService#listScopeRoleHolderIds}。ロールと在籍の和で、有効な利用者だけ。
 *       非公開チームでは正式メンバー以上だけ）に入る。</li>
 *   <li>在籍中である（回答の受付が在籍を求めるため、ロールだけの人は回答できない）。</li>
 *   <li>そのスコープの明示の GUEST ロールを持たない（F03.6: GUEST は対象外。GUEST は在籍行を持つことがある）。</li>
 * </ul>
 *
 * <p>自前ではトランザクションを開かない。{@code GROUP} スコープは所属を解決できないため対象者なし。</p>
 */
@Component
@RequiredArgsConstructor
public class SafetyCheckAudienceResolver {

    private static final String GUEST_ROLE = "GUEST";

    private final RoleService roleService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /** 現在の対象者のユーザー ID（昇順・重複なし）。照会の回数は人数に比例しない。 */
    public List<Long> resolveTargetUserIds(SafetyCheckScopeType scopeType, Long scopeId) {
        if (scopeType == SafetyCheckScopeType.GROUP) {
            return List.of();
        }
        List<Long> candidates = roleService.listScopeRoleHolderIds(scopeType.name(), scopeId);
        Set<Long> members = scopeType == SafetyCheckScopeType.TEAM
                ? scopeContentAccessGate.filterAccessibleUserIdsInTeam(scopeId, candidates)
                : scopeContentAccessGate.filterOrganizationMembersWithoutExemption(scopeId, candidates);
        Set<Long> guests = new HashSet<>(findGuestUserIds(scopeType, scopeId));
        return members.stream().filter(userId -> !guests.contains(userId)).sorted().toList();
    }

    /**
     * 発動時点で在籍していた、今も対象者で、まだ回答していない人（昇順）。発動後・終了後に加入した人は含めない
     * （発動時に確定した分母に入っておらず、発動の通知も受けていない）。
     *
     * @param activatedAt 発動時刻（安否確認の {@code createdAt}）
     */
    public List<Long> resolveUnrespondedUserIds(SafetyCheckScopeType scopeType, Long scopeId, LocalDateTime activatedAt,
                                                Collection<Long> respondedUserIds) {
        List<Long> targets = resolveTargetUserIds(scopeType, scopeId);
        if (targets.isEmpty()) {
            return targets;
        }
        Set<Long> membersAtActivation = roleService.listScopeMemberIdsAt(scopeType.name(), scopeId, activatedAt);
        Set<Long> responded = new HashSet<>(respondedUserIds);
        return targets.stream()
                .filter(userId -> membersAtActivation.contains(userId) && !responded.contains(userId)).toList();
    }

    /** そのスコープで明示の GUEST ロールを持つか（在籍の有無は見ない）。 */
    public boolean isGuest(Long userId, SafetyCheckScopeType scopeType, Long scopeId) {
        return scopeType != SafetyCheckScopeType.GROUP && findGuestUserIds(scopeType, scopeId).contains(userId);
    }

    private List<Long> findGuestUserIds(SafetyCheckScopeType scopeType, Long scopeId) {
        return scopeType == SafetyCheckScopeType.TEAM
                ? roleService.getUserIdsByTeamIdAndRoleName(scopeId, GUEST_ROLE)
                : roleService.getUserIdsByOrganizationIdAndRoleName(scopeId, GUEST_ROLE);
    }
}
