package com.mannschaft.app.shift.service;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.shift.ShiftArchivePolicy;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import com.mannschaft.app.shift.event.ShiftArchivedEvent;
import com.mannschaft.app.shift.repository.ShiftChangeRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * シフト自動アーカイブバッチサービス。
 * 終了日から 7 日経過した PUBLISHED スケジュールを毎日 AM 3:00 に ARCHIVED へ遷移する。
 * ARCHIVED 遷移時に OPEN 状態の変更依頼を自動 WITHDRAWN にする。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ShiftAutoArchiveBatchService {

    private static final int BATCH_SIZE = 100;

    private final ShiftScheduleRepository scheduleRepository;
    private final ShiftChangeRequestRepository changeRequestRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final ShiftPublicationReservationService publicationReservations;
    private final PlatformTransactionManager transactionManager;

    /**
     * 毎日 AM 3:00（JST）に実行。終了から 7 日超過した PUBLISHED スケジュールをアーカイブする。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_SHIFT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "止めても PUBLISHED のまま滞留するだけで既存行は壊れず、再開後の同一バッチが終了 7 日超過という同じ条件で取りこぼしなく拾い直す")
    @BatchEndpoint(name = "shift-auto-archive-daily", description = "終了 7 日経過の PUBLISHED シフトを毎日 03:00 に ARCHIVED へ遷移する")
    @Scheduled(cron = "0 0 3 * * *", zone = "Asia/Tokyo")
    @SchedulerLock(name = "shift_auto_archive", lockAtMostFor = "PT30M", lockAtLeastFor = "PT5M")
    public void runArchive() {
        log.info("シフト自動アーカイブバッチ開始");
        // 猶予日数はアーカイブ解除の期限と同じ定数（ShiftArchivePolicy）から導く
        LocalDate cutoff = ShiftArchivePolicy.archiveCutoff(LocalDate.now(ShiftArchivePolicy.ZONE));
        List<Long> targets = scheduleRepository.findPublishedExpiredCandidateIds(cutoff, PageRequest.of(0, BATCH_SIZE));
        var candidateTx = new TransactionTemplate(transactionManager);
        candidateTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);

        int archived = 0;
        int skipped = 0;
        for (Long scheduleId : targets) {
            try {
                if (Boolean.TRUE.equals(candidateTx.execute(status -> archiveCandidate(scheduleId, cutoff)))) {
                    archived++;
                    log.info("シフト自動アーカイブ: scheduleId={}", scheduleId);
                } else {
                    skipped++;
                }
            } catch (ObjectOptimisticLockingFailureException e) {
                skipped++;
                log.warn("楽観ロック競合によりスキップ: scheduleId={}", scheduleId);
            } catch (RuntimeException e) {
                skipped++;
                if (ShiftPublicationReservationBusyException.causedByNoWait(e)) {
                    log.debug("シフト親または予約のロック競合により次回へ持ち越し: scheduleId={}", scheduleId);
                } else {
                    log.error("自動アーカイブ失敗: scheduleId={}", scheduleId, e);
                }
            }
        }
        log.info("シフト自動アーカイブバッチ完了: archived={}, skipped={}, 対象={}", archived, skipped, targets.size());
    }

    private boolean archiveCandidate(Long scheduleId, LocalDate cutoff) {
        // 候補を選んだ後に状態や予約が変わり得るため、親行を取った短いTXで照合し直す。
        var schedule = scheduleRepository.findByIdForUpdateNoWait(scheduleId).orElse(null);
        if (schedule == null || schedule.getDeletedAt() != null || schedule.getStatus() != ShiftScheduleStatus.PUBLISHED
                || !schedule.getEndDate().isBefore(cutoff) || publicationReservations.hasActiveReservation(scheduleId)) {
            return false;
        }

        schedule.archive();
        scheduleRepository.save(schedule);
        int withdrawn = changeRequestRepository.withdrawOpenRequestsByScheduleId(
                scheduleId, LocalDateTime.now());
        if (withdrawn > 0) {
            log.info("OPEN 変更依頼を自動 WITHDRAWN: scheduleId={}, 件数={}", scheduleId, withdrawn);
        }

        // AFTER_COMMIT の購読はアーカイブと変更依頼取り下げがコミットされた後に走る。
        eventPublisher.publishEvent(new ShiftArchivedEvent(
                scheduleId, schedule.getTeamId(), null, schedule.getPublicationGeneration()));
        return true;
    }
}
