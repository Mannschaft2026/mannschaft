package com.mannschaft.app.team.service;

import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.recruitment.service.TeamWaiverScopeLock;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** 欠席免除の確定TXで、操作スコープの行を共有ロックし閉鎖世代を取得する。 */
@Service
@RequiredArgsConstructor
public class TeamWaiverScopeLockAdapter implements TeamWaiverScopeLock {

    private final TeamRepository teamRepository;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public Long lockForWaiver(Long scopeId) {
        return teamRepository.findByIdForShare(scopeId)
                .map(TeamEntity::getClosureGeneration)
                .orElse(null);
    }
}
