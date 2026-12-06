package com.mannschaft.app.team.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverReasonCleanupService;
import com.mannschaft.app.team.TeamErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.Assert;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** SYSTEM_ADMIN認可済みのチーム復元を、理由消去のコミット後に行う。 */
@Service
@RequiredArgsConstructor
public class TeamRestoreService {

    private final TeamWaiverScopeLifecycleQuery lifecycleQuery;
    private final RecruitmentNoShowWaiverReasonCleanupService reasonCleanup;
    private final TeamRestoreTransaction restoreTransaction;
    private final TeamOrgLifecycleCleanupService affiliationCleanup;
    private final TeamAffiliationOrganizationPort organizationPort;

    /** 理由消去と復元はそれぞれの所有ドメインで確定する。外部TX内からは実行しない。 */
    @Caching(evict = {
            @CacheEvict(value = "team-detail", allEntries = true),
            @CacheEvict(value = "team-search", allEntries = true),
            // issue #2496: 論理削除の復元は @SQLRestriction("deleted_at IS NULL") の効き方が反転するため、
            // teamFriendList も失効させる必要がある。
            // deleteTeam で全消し → TTL(30分) の間に誰かが一覧を引くと toView の .orElse(null) により
            // friendTeamName = null がキャッシュされる → restoreTeam しても失効しなければ
            // 復元後もフレンド名が空欄のまま最大 30 分表示され続ける。
            @CacheEvict(value = "teamFriendList", allEntries = true)
    })
    public void restoreTeam(Long teamId, Long userId) {
        Assert.state(!TransactionSynchronizationManager.isActualTransactionActive(),
                "チーム復元は外部トランザクション内から実行できません");
        ScopeClosureState state = lifecycleQuery.readCommittedState(teamId)
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_001));
        if (!state.deleted()) {
            throw new BusinessException(TeamErrorCode.TEAM_006);
        }
        // 閉鎖世代を導入する前に削除された世代0には、より古い免除は存在しない。
        if (state.closureGeneration() != 0L) {
            reasonCleanup.eraseBeforeClosureGeneration(RecruitmentScopeType.TEAM, teamId, state.closureGeneration());
        }
        Map<Long, String> organizationSlugs = findOrganizationSlugsForRestore(teamId);
        restoreTransaction.restore(teamId, userId, state.closureGeneration(), organizationSlugs);
    }

    private Map<Long, String> findOrganizationSlugsForRestore(Long teamId) {
        Set<Long> organizationIds = affiliationCleanup.findPendingOrganizationIdsForRestore(teamId);
        if (organizationIds.isEmpty()) {
            return Map.of();
        }
        // 組織の宛先情報は PRIMARY で先に取得し、復元TXには参照値だけを渡す。
        return organizationPort.findClosureStatesIncludingDeleted(organizationIds).values().stream()
                .filter(state -> !state.deleted())
                .collect(Collectors.toUnmodifiableMap(
                        TeamAffiliationOrganizationPort.OrganizationClosureState::id,
                        TeamAffiliationOrganizationPort.OrganizationClosureState::slug));
    }
}
