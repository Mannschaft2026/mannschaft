package com.mannschaft.app.moderation.person;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.moderation.ModerationErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import static com.mannschaft.app.moderation.person.PersonReportDtos.*;

/** 人通報だけを更新する独立トランザクション。 */
@Service
@RequiredArgsConstructor
public class PersonReportTransaction {
    private final PersonReportRepository reports;
    private final PersonReportHistoryRepository history;
    private final Clock clock;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Created create(Long actor, Long target, String type, Long scope, Create request) {
        var report = new PersonReportEntity();
        report.setScopeType(type); report.setScopeId(scope); report.setReporterUserId(actor); report.setTargetUserId(target);
        report.setReason(request.reason().name()); report.setDescription(request.description()); report.setStatus("OPEN");
        Instant now = clock.instant(); report.setCreatedAt(now); report.setUpdatedAt(now);
        reports.saveAndFlush(report);
        return new Created(report.getId().toString(), report.getStatus());
    }

    /** 対応結果の表示に必要な値だけをトランザクション外へ渡す。 */
    public record OutcomeResult(UUID id, String status, String reason, String description, Long targetUserId,
                                Instant createdAt, Instant reviewedAt) { }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public OutcomeResult outcome(Long actor, String type, Long scope, UUID id, String status) {
        var report = reports.findVisibleForUpdate(id, type, scope, actor)
                .orElseThrow(() -> new BusinessException(ModerationErrorCode.REPORT_NOT_FOUND));
        if (!report.getStatus().equals("OPEN") && !report.getStatus().equals(status))
            throw new BusinessException(ModerationErrorCode.INVALID_REPORT_STATUS);
        if (report.getStatus().equals("OPEN")) {
            Instant now = clock.instant(); report.setStatus(status); report.setReviewedAt(now); report.setUpdatedAt(now);
            var action = new PersonReportHistoryEntity(); action.setReportId(id); action.setActorUserId(actor);
            action.setAction(status); action.setCreatedAt(now); action.setUpdatedAt(now); history.save(action);
        }
        return new OutcomeResult(report.getId(), report.getStatus(), report.getReason(), report.getDescription(),
                report.getTargetUserId(), report.getCreatedAt(), report.getReviewedAt());
    }
}
