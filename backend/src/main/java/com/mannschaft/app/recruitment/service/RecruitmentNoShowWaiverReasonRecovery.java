package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.ScopeClosureState;
import com.mannschaft.app.organization.service.OrganizationWaiverScopeLifecycleQuery;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.team.service.TeamWaiverScopeLifecycleQuery;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 削除の速報と日次回復を、スコープ所有TXと募集所有TXに分けて進める。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverReasonRecovery {

    private static final int SCOPE_PAGE_SIZE = 100;

    private final TeamWaiverScopeLifecycleQuery teamLifecycle;
    private final OrganizationWaiverScopeLifecycleQuery organizationLifecycle;
    private final RecruitmentNoShowWaiverReasonCleanupService reasonCleanup;

    /**
     * 削除イベントは起床の合図とし、PRIMARYで現在も削除中の世代だけを使う。
     * 先に復元済みなら復元前に消去が確定しており、古い世代で再実行しても新しい理由は消えない。
     */
    public void recoverDeletedScope(RecruitmentScopeType scopeType, Long scopeId) {
        Optional<ScopeClosureState> state = switch (scopeType) {
            case TEAM -> teamLifecycle.readCommittedState(scopeId);
            case ORGANIZATION -> organizationLifecycle.readCommittedState(scopeId);
            case GLOBAL, PERSONAL -> throw new IllegalArgumentException("募集免除の操作スコープはチームか組織です");
        };
        state.filter(ScopeClosureState::deleted).filter(deleted -> deleted.closureGeneration() != 0L)
                .ifPresent(deleted -> reasonCleanup
                        .eraseBeforeClosureGeneration(scopeType, scopeId, deleted.closureGeneration()));
    }

    /** 加盟・制限の有無に依存せず、免除履歴があるスコープを型別に再確認する。 */
    public void recoverDeletedScopes() {
        recover(RecruitmentScopeType.TEAM);
        recover(RecruitmentScopeType.ORGANIZATION);
    }

    private void recover(RecruitmentScopeType type) {
        long cursor = 0L;
        while (true) {
            List<Long> candidateIds;
            try {
                candidateIds = reasonCleanup.findRecordedScopeIdsAfter(type, cursor, SCOPE_PAGE_SIZE);
            } catch (RuntimeException e) {
                log.error("募集免除理由の回復候補を取得できません: scopeType={}, cursor={}", type, cursor, e);
                return;
            }
            if (candidateIds.isEmpty()) {
                return;
            }
            cursor = candidateIds.getLast();
            try {
                Map<Long, Long> deleted = type == RecruitmentScopeType.TEAM
                        ? teamLifecycle.findDeletedGenerations(candidateIds)
                        : organizationLifecycle.findDeletedGenerations(candidateIds);
                deleted.forEach((scopeId, generation) -> eraseForRecovery(type, scopeId, generation));
            } catch (RuntimeException e) {
                log.error("募集免除理由の回復対象を確認できません: scopeType={}, cursor={}", type, cursor, e);
            }
        }
    }

    private void eraseForRecovery(RecruitmentScopeType type, Long scopeId, long generation) {
        if (generation == 0L) {
            return;
        }
        try {
            reasonCleanup.eraseBeforeClosureGeneration(type, scopeId, generation);
        } catch (RuntimeException e) {
            log.error("募集免除理由を消去できません（次回に再試行）: scopeType={}, scopeId={}", type, scopeId, e);
        }
    }
}
