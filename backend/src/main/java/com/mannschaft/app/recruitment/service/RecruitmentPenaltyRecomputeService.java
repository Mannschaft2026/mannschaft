package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.recruitment.PenaltyLiftReason;
import com.mannschaft.app.recruitment.RecruitmentScopeType;
import com.mannschaft.app.recruitment.event.RecruitmentPenaltyLiftedNotificationEvent;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentPenaltySettingRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentUserPenaltyRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

@Service
@RequiredArgsConstructor
public class RecruitmentPenaltyRecomputeService {

    private final RecruitmentUserPenaltyRepository penalties;
    private final RecruitmentPenaltySettingRepository settings;
    private final RecruitmentNoShowRecordRepository noShows;
    private final ApplicationEventPublisher events;
    private final Clock utcClock;

    /** 処分の発動・免除の確定と同じ対象者ロックを使う。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean recompute(Long penaltyId, Long userId) {
        if (penalties.lockUserForPenalty(userId) == null || penalties.lockUnliftedPenalty(penaltyId).isEmpty()) {
            return false;
        }

        // 外側の RR トランザクションがあっても、古い候補一覧から別の処理が解除済みの行に到達し得る。
        // 上のロック付きスカラー読み取りは該当行を返さず、集計や更新へ進まない。
        RecruitmentPenaltyTransactions.requireReadCommittedWrite();
        var penalty = penalties.findById(penaltyId).orElseThrow();
        var cutoff = utcClock.instant();
        LocalDateTime wallCutoff = LocalDateTime.ofInstant(cutoff, UserZoneLocalDateTimeParser.SERVER_ZONE);
        if (!userId.equals(penalty.getUserId()) || !penalty.getExpiresAt().isAfter(wallCutoff)) {
            return false;
        }

        var setting = settings.findById(penalty.getTriggeredBySettingId()).orElse(null);
        if (setting != null && setting.isEnabled()) {
            long count = noShows.countConfirmedNoShowsForPenalty(userId, setting.getThresholdPeriodDays(),
                    penalty.getScopeType() == RecruitmentScopeType.GLOBAL,
                    setting.getScopeType().name(), setting.getScopeId(), ChronoUnit.MICROS.between(Instant.EPOCH, cutoff));
            if (count >= setting.getThresholdCount()) {
                return false;
            }
        }
        PenaltyLiftReason reason = PenaltyLiftReason.DISPUTE_REVOKED;
        if (penalties.liftUnliftedPenalty(penaltyId, wallCutoff, reason) != 1) {
            return false;
        }
        events.publishEvent(new RecruitmentPenaltyLiftedNotificationEvent(
                penaltyId, userId, penalty.getScopeType(), penalty.getScopeId(), reason));
        return true;
    }
}
