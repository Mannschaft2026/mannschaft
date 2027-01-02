package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.ShiftMapper;
import com.mannschaft.app.shift.dto.ShiftAuthoringCandidatesResponse;
import com.mannschaft.app.shift.dto.ShiftAuthoringCandidatesResponse.Candidate;
import com.mannschaft.app.shift.dto.ShiftAuthoringCandidatesResponse.SlotPreference;
import com.mannschaft.app.shift.entity.MemberAvailabilityDefaultEntity;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftSlotEntity;
import com.mannschaft.app.shift.repository.MemberAvailabilityDefaultRepository;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.shift.repository.ShiftSlotRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 認可済み候補について、自ドメインだけを一定本数のクエリで読み取る。 */
@Service
@RequiredArgsConstructor
public class ShiftAuthoringCandidatesService {
    private static final int DAYS_IN_WEEK = 7;
    private final ShiftScheduleRepository scheduleRepository;
    private final ShiftSlotRepository slotRepository;
    private final ShiftRequestRepository requestRepository;
    private final MemberAvailabilityDefaultRepository availabilityRepository;
    private final ShiftMapper mapper;

    /** 日付の業務検証はFacadeの認可後。枠指定希望は現存する対象日枠と突き合わせる。 */
    @Transactional(readOnly = true)
    public ShiftAuthoringCandidatesResponse getAuthoringCandidates(Long scheduleId, LocalDate date,
                                                                 List<Long> candidateIds, Map<Long, String> names) {
        var schedule = scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new BusinessException(ShiftErrorCode.SHIFT_SCHEDULE_NOT_FOUND));
        if (date == null || date.isBefore(schedule.getStartDate()) || date.isAfter(schedule.getEndDate())) {
            throw new BusinessException(CommonErrorCode.COMMON_001);
        }
        if (candidateIds.isEmpty()) {
            return new ShiftAuthoringCandidatesResponse(date, List.of());
        }
        Map<Long, ShiftSlotEntity> slots = slotRepository
                .findByScheduleIdAndSlotDateOrderByStartTimeAsc(scheduleId, date).stream()
                .collect(Collectors.toMap(ShiftSlotEntity::getId, Function.identity()));
        Map<Long, List<ShiftRequestEntity>> requests = requestRepository.findByScheduleIdAndSlotDate(scheduleId, date)
                .stream().collect(Collectors.groupingBy(ShiftRequestEntity::getUserId));
        Map<Long, MemberAvailabilityDefaultEntity> defaults = availabilityRepository
                .findByTeamIdAndDayOfWeekAndUserIdInOrderByStartTimeAscIdAsc(
                        schedule.getTeamId(), date.getDayOfWeek().getValue() % DAYS_IN_WEEK, candidateIds)
                .stream().collect(Collectors.toMap(MemberAvailabilityDefaultEntity::getUserId,
                        Function.identity(), (first, ignored) -> first, LinkedHashMap::new));
        List<Candidate> candidates = new ArrayList<>();
        for (Long userId : candidateIds) {
            List<ShiftRequestEntity> memberRequests = requests.getOrDefault(userId, List.of());
            List<SlotPreference> preferences = memberRequests.stream()
                    .filter(request -> request.getSlotId() != null && slots.containsKey(request.getSlotId()))
                    .map(request -> mapper.toAuthoringSlotPreference(request, slots.get(request.getSlotId())))
                    .sorted(Comparator.comparing(SlotPreference::startTime).thenComparing(SlotPreference::slotId)).toList();
            var dayPreference = memberRequests.stream().filter(request -> request.getSlotId() == null)
                    .findFirst().map(mapper::toAuthoringPreference).orElse(null);
            candidates.add(new Candidate(userId, names.get(userId), preferences, dayPreference,
                    mapper.toAuthoringAvailability(defaults.get(userId))));
        }
        return new ShiftAuthoringCandidatesResponse(date, candidates);
    }
}
