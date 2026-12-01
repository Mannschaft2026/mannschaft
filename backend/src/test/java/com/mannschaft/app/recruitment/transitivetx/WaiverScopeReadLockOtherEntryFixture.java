package com.mannschaft.app.recruitment.transitivetx;

import com.mannschaft.app.recruitment.service.TeamWaiverScopeLock;
import org.springframework.transaction.annotation.Transactional;

/** 募集の確定経路以外から、本物の操作スコープ共有ロックを呼び出す負検体。 */
public class WaiverScopeReadLockOtherEntryFixture {
    private final TeamWaiverScopeLock teamWaiverScopeLock;

    public WaiverScopeReadLockOtherEntryFixture(TeamWaiverScopeLock teamWaiverScopeLock) {
        this.teamWaiverScopeLock = teamWaiverScopeLock;
    }

    @Transactional
    public Long lockFromOtherEntry(Long scopeId) {
        return teamWaiverScopeLock.lockForWaiver(scopeId);
    }
}
