package com.mannschaft.app.schedule.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.dto.SchedulePublicPeriod;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * 公開イベントに紐付く予定の日時を、未ログインの公開ページへ渡す照会窓口（F19.1 §4.4）。
 *
 * <p>「日時を公開してよいか」は予定の公開範囲の意味を知るこのドメインが決め、呼び出し側に判定を持たせない。返すのは、
 * 指定したチーム・組織そのものの予定で、スコープの全員に見え（{@link ScheduleEntity#isExternallyShareable()}）、中止も
 * 論理削除もされていないものの日時だけ。条件を満たさない ID は結果に含めず、理由も返さない。</p>
 *
 * <p>所属の照合は省けない。イベントの作成・更新は {@code scheduleId} がどのスコープの予定かを検証しないため、照合しないと
 * 他のチームや個人の予定の日時が公開ページに出る。</p>
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class SchedulePublicPeriodService {

    private final ScheduleRepository scheduleRepository;

    /** チームの予定のうち、日時を公開してよいものを ID ごとに返す。 */
    public Map<Long, SchedulePublicPeriod> findTeamPeriods(Long teamId, Collection<Long> scheduleIds) {
        return findPeriods(scheduleIds, schedule -> Objects.equals(schedule.getTeamId(), teamId));
    }

    /** 組織の予定のうち、日時を公開してよいものを ID ごとに返す。 */
    public Map<Long, SchedulePublicPeriod> findOrganizationPeriods(Long organizationId, Collection<Long> scheduleIds) {
        return findPeriods(scheduleIds, schedule -> Objects.equals(schedule.getOrganizationId(), organizationId));
    }

    private Map<Long, SchedulePublicPeriod> findPeriods(Collection<Long> scheduleIds,
                                                        Predicate<ScheduleEntity> belongsToScope) {
        Set<Long> ids = scheduleIds.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        if (ids.isEmpty()) {
            return Map.of();
        }
        // 論理削除は ScheduleEntity の @SQLRestriction で除かれる
        return scheduleRepository.findAllById(ids).stream()
                .filter(belongsToScope)
                .filter(ScheduleEntity::isExternallyShareable)
                .filter(schedule -> schedule.getStatus() != ScheduleStatus.CANCELLED)
                .collect(Collectors.toMap(ScheduleEntity::getId, schedule -> new SchedulePublicPeriod(
                        toOffsetDateTime(schedule.getStartAt()), toOffsetDateTime(schedule.getEndAt()),
                        Boolean.TRUE.equals(schedule.getAllDay()))));
    }

    /** サーバー保持形式（{@code SERVER_ZONE} の壁時計）を、時差つきの日時へ変換する。 */
    private static OffsetDateTime toOffsetDateTime(LocalDateTime value) {
        return value == null ? null : value.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime();
    }
}
