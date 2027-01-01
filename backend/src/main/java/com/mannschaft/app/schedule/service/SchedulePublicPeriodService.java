package com.mannschaft.app.schedule.service;

import com.mannschaft.app.schedule.dto.SchedulePublicPeriod;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.Map;

/** 未ログインの公開ページへ予定の日時だけを渡す照会窓口（F19.1）。実装は次のコミットで入れる。 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SchedulePublicPeriodService {

    private final ScheduleRepository scheduleRepository;

    public Map<Long, SchedulePublicPeriod> findTeamPeriods(Long teamId, Collection<Long> scheduleIds) {
        return Map.of();
    }

    public Map<Long, SchedulePublicPeriod> findOrganizationPeriods(Long organizationId, Collection<Long> scheduleIds) {
        return Map.of();
    }
}
