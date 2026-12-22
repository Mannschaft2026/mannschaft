package com.mannschaft.app.moderation.person;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.RetryAfterBusinessException;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.moderation.ReportReason;
import com.mannschaft.app.moderation.ModerationErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import static com.mannschaft.app.moderation.person.PersonReportDtos.*;

/** 人通報だけを更新する独立トランザクション。 */
@Service
@RequiredArgsConstructor
public class PersonReportTransaction {
    private static final String PLATFORM = "PLATFORM";
    private static final long PLATFORM_SCOPE = 0L;
    private static final int PLATFORM_LIMIT = 5;
    private static final Duration PLATFORM_WINDOW = Duration.ofHours(24);

    private final PersonReportRepository reports;
    private final PersonReportHistoryRepository history;
    private final Clock clock;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Created create(Long actor, Long target, String type, Long scope, Create request) {
        return save(actor, target, type, scope, request.reason(), request.description(), clock.instant());
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Created createPlatform(Long actor, Long target, PlatformCreate request) {
        if (reports.existsByScopeTypeAndScopeIdAndReporterUserIdAndTargetUserIdAndStatus(PLATFORM, PLATFORM_SCOPE, actor, target, "OPEN"))
            throw new BusinessException(ModerationErrorCode.REPORT_ALREADY_EXISTS);
        Instant now = clock.instant();
        var dates = reports.findRecentPlatformDates(actor, now.minus(PLATFORM_WINDOW), PageRequests.of(0, PLATFORM_LIMIT, PLATFORM_LIMIT));
        if (dates.size() >= PLATFORM_LIMIT) {
            var remaining = Duration.between(now, dates.get(0).plus(PLATFORM_WINDOW));
            long seconds = remaining.getSeconds() + (remaining.getNano() > 0 ? 1 : 0);
            throw new RetryAfterBusinessException(ModerationErrorCode.REPORT_RATE_LIMITED, seconds);
        }
        return save(actor, target, PLATFORM, PLATFORM_SCOPE, request.reason(), request.description(), now);
    }

    private Created save(Long actor, Long target, String type, Long scope, ReportReason reason, String description, Instant now) {
        var report = new PersonReportEntity();
        report.setScopeType(type); report.setScopeId(scope); report.setReporterUserId(actor); report.setTargetUserId(target);
        report.setReason(reason.name()); report.setDescription(description); report.setStatus("OPEN");
        report.setCreatedAt(now); report.setUpdatedAt(now);
        reports.saveAndFlush(report);
        return new Created(report.getId().toString(), report.getStatus());
    }

    /** 対応結果の表示に必要な値だけをトランザクション外へ渡す。 */
    public record OutcomeResult(UUID id, String status, String reason, String description, Long targetUserId,
                                Instant createdAt, Instant reviewedAt) { }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public OutcomeResult outcome(Long actor, String type, Long scope, UUID id, String status) {
        var report = (PLATFORM.equals(type) ? reports.findPlatformVisibleForUpdate(id, actor)
                : reports.findVisibleForUpdate(id, type, scope, actor))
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
