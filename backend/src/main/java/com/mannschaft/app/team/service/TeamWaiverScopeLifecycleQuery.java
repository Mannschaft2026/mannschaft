package com.mannschaft.app.team.service;

import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.team.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/** 欠席免除の理由表示・消去が必要とするスコープの状態を、所有ドメインのPRIMARYから読む。 */
@Service
@RequiredArgsConstructor
public class TeamWaiverScopeLifecycleQuery {

    private final TeamRepository teamRepository;

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Optional<ScopeClosureState> readCommittedState(Long scopeId) {
        return teamRepository.findByIdIncludingDeleted(scopeId)
                .map(scope -> new ScopeClosureState(scope.getDeletedAt() != null, scope.getClosureGeneration()));
    }

    /** 募集側の候補ID集合のうち、現在削除されているスコープだけを引く。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public Map<Long, Long> findDeletedGenerations(Collection<Long> scopeIds) {
        if (scopeIds.isEmpty()) {
            return Map.of();
        }
        return teamRepository.findDeletedWaiverScopeGenerations(scopeIds).stream()
                .collect(Collectors.toUnmodifiableMap(
                        ScopeClosureState.DeletedGenerationRow::getId,
                        ScopeClosureState.DeletedGenerationRow::getClosureGeneration));
    }
}
