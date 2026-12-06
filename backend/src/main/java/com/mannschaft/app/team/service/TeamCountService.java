package com.mannschaft.app.team.service;

import com.mannschaft.app.team.repository.TeamRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** チーム数をチームドメイン内で取得する。 */
@Service
@RequiredArgsConstructor
public class TeamCountService {

    private final TeamRepository teamRepository;

    @Transactional(readOnly = true)
    public long countTeams() {
        return teamRepository.count();
    }
}
