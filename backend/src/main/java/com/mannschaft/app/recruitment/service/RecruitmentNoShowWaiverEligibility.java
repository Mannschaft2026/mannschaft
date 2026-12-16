package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentNoShowWaiverOutcome;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverCandidateResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPenaltyEvidence;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentUserPenaltyEntity;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository.WaiverRecord;
import com.mannschaft.app.recruitment.repository.RecruitmentPenaltySettingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

@Component
@RequiredArgsConstructor
class RecruitmentNoShowWaiverEligibility {

    private final RecruitmentNoShowRecordRepository noShows;
    private final RecruitmentUserPenaltyRepository penalties;
    private final RecruitmentPenaltySettingRepository settings;
    private final Clock utcClock;

    Cutoff cutoff() {
        Instant instant = utcClock.instant().truncatedTo(ChronoUnit.MICROS);
        return new Cutoff(instant, ChronoUnit.MICROS.between(Instant.EPOCH, instant));
    }

    WaiverRecord ownAnchor(RecruitmentScopeType scopeType, Long scopeId, Long anchorId) {
        return noShows.findOwnWaiverAnchor(scopeType.name(), scopeId, anchorId)
                .orElseThrow(RecruitmentNoShowWaiverEligibility::notFound);
    }

    void requireOwnedSelection(RecruitmentScopeType type, Long scopeId, Long targetId, List<Long> selectedIds) {
        if (noShows.countOwnWaiverRecords(type.name(), scopeId, targetId, selectedIds) != selectedIds.size()) {
            throw invalidSelection();
        }
    }

    List<WaiverRecord> candidates(
            RecruitmentScopeType type, Long scopeId, Long targetId, Cutoff cutoff) {
        return noShows.findWaiverCandidates(type.name(), scopeId, targetId, cutoff.epochMicros());
    }

    Evaluation evaluate(RecruitmentScopeType type, Long scopeId, Long targetId, Long anchorId,
            List<Long> selectedIds, Cutoff cutoff, boolean confirmedRequest) {
        List<Long> candidateIds = candidates(type, scopeId, targetId, cutoff).stream()
                .map(WaiverRecord::getRecordId).toList();
        var candidateSet = new HashSet<>(candidateIds);
        if (!candidateSet.contains(anchorId) || !candidateSet.containsAll(selectedIds)) {
            throw confirmedRequest ? stalePreview() : invalidSelection();
        }

        List<RecruitmentUserPenaltyEntity> applicable =
                penalties.findActiveWaiverPenalties(targetId, type, scopeId, cutoff.legacyPenaltyTime());
        Map<Long, RecruitmentPenaltySettingEntity> settingById = settings.findAllById(applicable.stream()
                        .map(RecruitmentUserPenaltyEntity::getTriggeredBySettingId).distinct().toList())
                .stream().collect(Collectors.toMap(RecruitmentPenaltySettingEntity::getId, Function.identity()));

        List<Decision> decisions = new ArrayList<>();
        for (var penalty : applicable) {
            var setting = settingById.get(penalty.getTriggeredBySettingId());
            if (setting == null || !setting.isEnabled()) {
                continue;
            }
            boolean allScopes = penalty.getScopeType() == RecruitmentScopeType.GLOBAL;
            var counts = noShows.countForWaiver(targetId, setting.getThresholdPeriodDays(), allScopes,
                    setting.getScopeType().name(), setting.getScopeId(), cutoff.epochMicros(), selectedIds);
            if (counts.getSelectedCount() > 0) {
                decisions.add(new Decision(penalty, setting, counts.getBeforeCount(),
                        counts.getBeforeCount() - counts.getSelectedCount()));
            }
        }
        if (decisions.isEmpty()) {
            throw confirmedRequest ? stalePreview() : invalidSelection();
        }
        return new Evaluation(candidateIds, List.copyOf(decisions), applicable.size());
    }

    static RecruitmentNoShowWaiverCandidateResponse toResponse(WaiverRecord row) {
        return new RecruitmentNoShowWaiverCandidateResponse(
                row.getRecordId(), Instant.EPOCH.plus(row.getRecordedAtMicros(), ChronoUnit.MICROS));
    }

    static BusinessException invalidSelection() {
        return new BusinessException(RecruitmentErrorCode.WAIVER_INVALID_SELECTION);
    }

    static BusinessException notFound() {
        return new BusinessException(RecruitmentErrorCode.NO_SHOW_RECORD_NOT_FOUND, HttpStatus.NOT_FOUND);
    }

    static BusinessException stalePreview() {
        return new BusinessException(RecruitmentErrorCode.WAIVER_PREVIEW_STALE, HttpStatus.CONFLICT);
    }

    record Cutoff(Instant instant, long epochMicros) {
        // 既存のペナルティ永続化 API が受け取るサーバー時刻に、使用直前で変換する。
        LocalDateTime legacyPenaltyTime() {
            return LocalDateTime.ofInstant(instant, UserZoneLocalDateTimeParser.SERVER_ZONE);
        }
    }

    record Evaluation(List<Long> candidateIds, List<Decision> decisions, int applicableCount) {
        RecruitmentNoShowWaiverOutcome outcome() {
            long lifted = decisions.stream().filter(Decision::shouldLift).count();
            if (lifted == 0) {
                return RecruitmentNoShowWaiverOutcome.CONTINUES;
            }
            return lifted == applicableCount ? RecruitmentNoShowWaiverOutcome.LIFTED
                    : RecruitmentNoShowWaiverOutcome.LIFTED_WITH_REMAINING_RESTRICTION;
        }
    }

    record Decision(RecruitmentUserPenaltyEntity penalty, RecruitmentPenaltySettingEntity setting,
            long before, long after) {
        boolean shouldLift() {
            return after < setting.getThresholdCount();
        }

        RecruitmentNoShowWaiverPenaltyEvidence evidence(boolean lifted) {
            return new RecruitmentNoShowWaiverPenaltyEvidence(penalty.getId(), setting.getId(),
                    penalty.getScopeType(), penalty.getScopeId(), setting.getScopeType(), setting.getScopeId(),
                    setting.getThresholdCount(), setting.getThresholdPeriodDays(), before, after, lifted,
                    lifted && before >= setting.getThresholdCount());
        }
    }
}
