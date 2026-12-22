package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverScopeAuditDetailResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverSelectedRecord;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverSystemAuditDetailResponse;
import com.mannschaft.app.recruitment.dto.RecruitmentNoShowWaiverTargetDetailResponse;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository.DetailRow;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowWaiverRepository.SelectedRow;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 閲覧権限を確認した詳細画面向けの PRIMARY 読み取り。 */
@Service
@RequiredArgsConstructor
public class RecruitmentNoShowWaiverDetailQueryService {

    private final RecruitmentNoShowWaiverRepository repository;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<RecruitmentNoShowWaiverReference> findTargetDetailReference(UUID operationId, Long targetUserId) {
        return repository.findTargetReference(operationId, targetUserId)
                .map(RecruitmentNoShowWaiverReferenceQuery::toReference);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<RecruitmentNoShowWaiverReference> findScopeAuditDetailReference(
            UUID operationId, RecruitmentScopeType scopeType, Long scopeId) {
        return repository.findScopeReference(operationId, scopeType, scopeId)
                .map(RecruitmentNoShowWaiverReferenceQuery::toReference);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<RecruitmentNoShowWaiverReference> findSystemAuditDetailReference(UUID operationId) {
        return repository.findSystemReference(operationId).map(RecruitmentNoShowWaiverReferenceQuery::toReference);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<RecruitmentNoShowWaiverTargetDetailResponse> findForTarget(
            UUID operationId, Long targetUserId, boolean includeReason) {
        return repository.findTargetDetail(operationId, targetUserId, includeReason).map(row ->
                new RecruitmentNoShowWaiverTargetDetailResponse(
                        row.getOperationId(), row.getCreatedAt(), row.getScopeType(), row.getScopeId(),
                        row.getSelectedCount(), row.getOutcome(), selectedRecords(row), row.getReason(),
                        row.getReason() == null));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<RecruitmentNoShowWaiverScopeAuditDetailResponse> findForScope(
            UUID operationId, RecruitmentScopeType scopeType, Long scopeId, boolean includeReason) {
        return repository.findScopeDetail(operationId, scopeType, scopeId, includeReason).map(row ->
                new RecruitmentNoShowWaiverScopeAuditDetailResponse(
                        row.getOperationId(), row.getCreatedAt(), row.getScopeType(), row.getScopeId(),
                        row.getSelectedCount(), row.getOutcome(), selectedRecords(row), row.getReason(),
                        row.getReason() == null, row.getActorUserId(), row.getTargetUserId()));
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<RecruitmentNoShowWaiverSystemAuditDetailResponse> findForSystem(
            UUID operationId, boolean includeReason) {
        return repository.findSystemDetail(operationId, includeReason).map(row -> {
            var evidence = repository.findSystemEvidence(operationId).orElseThrow();
            return new RecruitmentNoShowWaiverSystemAuditDetailResponse(
                    row.getOperationId(), row.getCreatedAt(), row.getScopeType(), row.getScopeId(),
                    row.getSelectedCount(), row.getOutcome(), selectedRecords(row), row.getReason(),
                    row.getReason() == null, row.getActorUserId(), row.getTargetUserId(),
                    evidence.getActualLift(), evidence.getQualifyingRelease(), evidence.getRepeatAlertRequested(),
                    evidence.getPriorQualifyingCount(), List.copyOf(evidence.getPenalties()));
        });
    }

    private List<RecruitmentNoShowWaiverSelectedRecord> selectedRecords(DetailRow row) {
        return repository.findSelectedRecords(row.getOperationId(), row.getTargetUserId()).stream()
                .map(RecruitmentNoShowWaiverDetailQueryService::toSelectedRecord).toList();
    }

    static RecruitmentNoShowWaiverSelectedRecord toSelectedRecord(SelectedRow row) {
        return new RecruitmentNoShowWaiverSelectedRecord(row.getNoShowRecordId(),
                row.getRecordedAt() == null ? null : row.getRecordedAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant());
    }
}
