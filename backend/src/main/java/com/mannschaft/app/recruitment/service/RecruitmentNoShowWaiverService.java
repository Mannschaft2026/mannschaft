package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverCandidateResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPenaltyEvidence;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverPreviewResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverResponse;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowWaiverRecordEntity;
import com.mannschaft.app.recruitment.event.RecruitmentNoShowWaiverAuditRequestedEvent;
import com.mannschaft.app.recruitment.event.RecruitmentNoShowWaiverCommittedEvent;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository.WaiverRecord;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeSet;

import static com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverEligibility.invalidSelection;
import static com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverEligibility.notFound;
import static com.mannschaft.app.recruitment.service.RecruitmentNoShowWaiverEligibility.stalePreview;

@Service
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverService {

    private static final int PAGE_SIZE = 20;
    private static final int MIN_REASON_CODE_POINTS = 150;
    private static final int MAX_REASON_CODE_POINTS = 4096;
    private static final int REPEAT_THRESHOLD = 3;

    private final RecruitmentNoShowWaiverEligibility eligibility;
    private final RecruitmentNoShowRecordRepository noShows;
    private final RecruitmentUserPenaltyRepository penalties;
    private final RecruitmentNoShowWaiverRepository waivers;
    private final RecruitmentNoShowWaiverRecordRepository links;
    private final TeamWaiverScopeLock teamScopeLock;
    private final OrganizationWaiverScopeLock organizationScopeLock;
    private final ApplicationEventPublisher events;

    // 免除済みの欠席記録が再び候補に現れないよう、PRIMARY から読む。
    @Transactional
    Page<WaiverRecord> findAnchors(RecruitmentScopeType type, Long scopeId, int page) {
        if (page < 0 || page > Integer.MAX_VALUE / PAGE_SIZE) {
            throw invalidSelection();
        }
        var cutoff = eligibility.cutoff();
        return noShows.findWaiverAnchors(type.name(), scopeId, cutoff.epochMicros(),
                PageRequest.of(page, PAGE_SIZE));
    }

    @Transactional
    public List<RecruitmentNoShowWaiverCandidateResponse> findCandidates(
            RecruitmentScopeType type, Long scopeId, Long anchorId) {
        WaiverRecord anchor = eligibility.ownAnchor(type, scopeId, anchorId);
        var candidates = eligibility.candidates(type, scopeId, anchor.getUserId(), eligibility.cutoff());
        if (candidates.stream().noneMatch(row -> row.getRecordId().equals(anchorId))) {
            return List.of();
        }
        return candidates.stream().map(RecruitmentNoShowWaiverEligibility::toResponse).toList();
    }

    @Transactional
    public RecruitmentNoShowWaiverPreviewResponse preview(
            RecruitmentScopeType type, Long scopeId, Long anchorId, List<Long> requestedIds) {
        WaiverRecord anchor = eligibility.ownAnchor(type, scopeId, anchorId);
        List<Long> selectedIds = validatedSelection(requestedIds);
        eligibility.requireOwnedSelection(type, scopeId, anchor.getUserId(), selectedIds);
        var result = eligibility.evaluate(type, scopeId, anchor.getUserId(), anchorId, selectedIds,
                eligibility.cutoff(), false);
        return new RecruitmentNoShowWaiverPreviewResponse(selectedIds.size(), result.outcome(),
                fingerprint(type, scopeId, anchorId, selectedIds, result));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RecruitmentNoShowWaiverResponse confirm(RecruitmentNoShowWaiverCommand command) {
        RecruitmentPenaltyTransactions.requireReadCommittedWrite();
        String reason = validatedReason(command.reason());
        List<Long> selectedIds = validatedSelection(command.selectedNoShowIds());
        if (command.previewFingerprint() == null || !command.previewFingerprint().matches("[0-9a-f]{64}")) {
            throw new BusinessException(CommonErrorCode.COMMON_001, HttpStatus.BAD_REQUEST);
        }

        RecruitmentScopeType type = command.scopeType();
        Long scopeId = command.scopeId();
        Long anchorId = command.anchorRecordId();
        Long targetId = eligibility.ownAnchor(type, scopeId, anchorId).getUserId();
        eligibility.requireOwnedSelection(type, scopeId, targetId, selectedIds);

        // 対象者またはスコープが異なる行をロックしない。行の所有を示す項目は変更されない。
        var recordIds = new TreeSet<>(selectedIds);
        recordIds.add(anchorId);
        for (Long recordId : recordIds) {
            var locked = noShows.findByIdForDisputeUpdate(recordId);
            if (locked.isEmpty() || !targetId.equals(locked.get().getUserId())) {
                throw recordId.equals(anchorId) ? notFound() : stalePreview();
            }
        }
        if (penalties.lockUserForPenalty(targetId) == null) {
            throw notFound();
        }
        Long generation = lockScope(type, scopeId);
        if (generation == null) {
            throw notFound();
        }
        for (Long penaltyId : penalties.findUnliftedWaiverPenaltyIds(targetId, type, scopeId)) {
            penalties.lockUnliftedPenalty(penaltyId);
        }

        var cutoff = eligibility.cutoff();
        var result = eligibility.evaluate(type, scopeId, targetId, anchorId, selectedIds, cutoff, true);
        if (!command.previewFingerprint().equals(fingerprint(type, scopeId, anchorId, selectedIds, result))) {
            throw stalePreview();
        }

        List<RecruitmentNoShowWaiverPenaltyEvidence> evidence = new ArrayList<>();
        for (var decision : result.decisions()) {
            boolean lifted = decision.shouldLift();
            if (lifted && penalties.liftForWaiver(decision.penalty().getId(), command.actorUserId(),
                    cutoff.legacyPenaltyTime(), decision.setting().getThresholdCount(),
                    decision.setting().getThresholdPeriodDays()) != 1) {
                throw stalePreview();
            }
            evidence.add(decision.evidence(lifted));
        }

        boolean actualLift = evidence.stream().anyMatch(RecruitmentNoShowWaiverPenaltyEvidence::lifted);
        boolean qualifying = evidence.stream().anyMatch(RecruitmentNoShowWaiverPenaltyEvidence::qualifying);
        if (actualLift) {
            requireLiftAllowance(command.actorUserId(), targetId, cutoff.instant());
        }
        int priorQualifying = qualifying
                ? waivers.findLatestQualifying(command.actorUserId(), targetId, Limit.of(REPEAT_THRESHOLD)).size() : 0;
        boolean repeatAlert = qualifying && priorQualifying + 1 >= REPEAT_THRESHOLD;

        var waiver = waivers.saveAndFlush(RecruitmentNoShowWaiverEntity.builder()
                .scopeType(type).scopeId(scopeId).scopeClosureGeneration(generation)
                .actorUserId(command.actorUserId()).targetUserId(targetId).createdAt(cutoff.instant())
                .reason(reason).selectedCount(selectedIds.size()).outcome(result.outcome())
                .actualLift(actualLift).qualifyingRelease(qualifying).priorQualifyingCount(priorQualifying)
                .repeatAlertRequested(repeatAlert).penaltyEvidence(evidence).build());
        links.saveAllAndFlush(selectedIds.stream()
                .map(recordId -> new RecruitmentNoShowWaiverRecordEntity(waiver.getId(), recordId)).toList());

        events.publishEvent(new RecruitmentNoShowWaiverAuditRequestedEvent(waiver.getId(), command.actorUserId(),
                targetId, type, scopeId, cutoff.instant(), selectedIds.size(), result.outcome()));
        events.publishEvent(new RecruitmentNoShowWaiverCommittedEvent(waiver.getId(), targetId, type, scopeId,
                selectedIds.getFirst(), command.actorDisplayName(), result.outcome(), repeatAlert));
        return new RecruitmentNoShowWaiverResponse(waiver.getId(), selectedIds.size(), result.outcome());
    }

    private Long lockScope(RecruitmentScopeType type, Long id) {
        return switch (type) {
            case TEAM -> teamScopeLock.lockForWaiver(id);
            case ORGANIZATION -> organizationScopeLock.lockForWaiver(id);
            default -> throw notFound();
        };
    }

    private void requireLiftAllowance(Long actorId, Long targetId, Instant cutoff) {
        Instant latestNew = waivers.findLatestActualLift(actorId, targetId, Limit.of(1))
                .stream().findFirst().orElse(null);
        var legacyValue = penalties.findLatestLegacyManualLiftMicros(targetId, actorId);
        Instant latestLegacy = legacyValue == null ? null : Instant.EPOCH.plus(legacyValue, ChronoUnit.MICROS);
        if (insideLiftWindow(latestNew, cutoff) || insideLiftWindow(latestLegacy, cutoff)) {
            throw new BusinessException(RecruitmentErrorCode.WAIVER_LIFT_RATE_LIMIT, HttpStatus.TOO_MANY_REQUESTS);
        }
    }

    private static boolean insideLiftWindow(Instant previous, Instant cutoff) {
        return previous != null && cutoff.isBefore(previous.plus(24, ChronoUnit.HOURS));
    }

    private static List<Long> validatedSelection(List<Long> ids) {
        if (ids == null || ids.isEmpty() || ids.stream().anyMatch(id -> id == null || id <= 0)
                || new HashSet<>(ids).size() != ids.size()) {
            throw invalidSelection();
        }
        return ids.stream().sorted().toList();
    }

    private static String validatedReason(String input) {
        if (input == null) {
            throw new BusinessException(RecruitmentErrorCode.WAIVER_INVALID_REASON);
        }
        String reason = input.strip();
        int codePoints = reason.codePointCount(0, reason.length());
        if (codePoints < MIN_REASON_CODE_POINTS || codePoints > MAX_REASON_CODE_POINTS) {
            throw new BusinessException(RecruitmentErrorCode.WAIVER_INVALID_REASON);
        }
        return reason;
    }

    private static String fingerprint(RecruitmentScopeType type, Long scopeId, Long anchorId,
            List<Long> selectedIds, RecruitmentNoShowWaiverEligibility.Evaluation result) {
        String input = "1|" + type + "|" + scopeId + "|" + anchorId + "|" + result.candidateIds()
                + "|" + selectedIds + "|" + result.outcome();
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required for waiver previews", e);
        }
    }
}
