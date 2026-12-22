package com.mannschaft.app.team.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.team.TeamErrorCode;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.event.TeamRestoredEvent;
import com.mannschaft.app.team.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;

/** 理由消去済みの閉鎖世代に対し、加盟の片付けとチーム復元を同じ所有TXで確定する。 */
@Slf4j
@Service
@RequiredArgsConstructor
class TeamRestoreTransaction {

    private final TeamRepository teamRepository;
    private final TeamOrgLifecycleCleanupService teamOrgLifecycleCleanupService;
    private final ApplicationEventPublisher eventPublisher;

    @Transactional
    void restore(Long teamId, Long userId, long generation, Map<Long, String> organizationSlugs) {
        TeamEntity team = teamRepository.findByIdIncludingDeletedForUpdate(teamId)
                .orElseThrow(() -> new BusinessException(TeamErrorCode.TEAM_001));
        // 加盟の片付けで永続化コンテキストがクリアされるため、ロック内で元の削除日時を控える。
        LocalDateTime originallyDeletedAt = team.getDeletedAt();
        if (originallyDeletedAt == null || team.getClosureGeneration() != generation) {
            throw new BusinessException(TeamErrorCode.TEAM_006);
        }
        teamOrgLifecycleCleanupService.cleanUpDeletedTeamForRestore(teamId, team.getName(), organizationSlugs);
        if (teamRepository.restoreById(teamId, generation) != 1) {
            throw new BusinessException(TeamErrorCode.TEAM_006);
        }
        eventPublisher.publishEvent(new TeamRestoredEvent(userId, teamId,
                originallyDeletedAt.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()));
        log.info("チーム復元完了: teamId={}", teamId);
    }
}
