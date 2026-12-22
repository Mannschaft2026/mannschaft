package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.recruitment.NoShowReason;
import com.mannschaft.app.recruitment.entity.RecruitmentNoShowRecordEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentParticipantEntity;
import com.mannschaft.app.recruitment.entity.RecruitmentPenaltySettingEntity;
import com.mannschaft.app.recruitment.event.RecruitmentNoShowNotificationEvent;
import com.mannschaft.app.recruitment.repository.RecruitmentNoShowRecordRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentParticipantRepository;
import com.mannschaft.app.recruitment.repository.RecruitmentPenaltySettingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * F03.11 Phase 5b: NO_SHOW 自動検出バッチ。
 *
 * <p>auto_no_show_detection=TRUE の設定があるスコープについて、
 * 開催終了から 24h 経過した時点でまだ CONFIRMED のままの参加者を自動 NO_SHOW マークする。</p>
 *
 * <p>マークは仮マーク（confirmed=FALSE）として記録され、
 * {@link RecruitmentNoShowConfirmBatch} によって 24h 後に確定される。</p>
 *
 * <p>ShedLock による分散ロックで多重起動を防止する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecruitmentNoShowDetectBatch {

    private final RecruitmentParticipantRepository participantRepository;
    private final RecruitmentNoShowRecordRepository noShowRepository;
    private final RecruitmentPenaltySettingRepository settingRepository;
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 毎時30分に実行（confirmバッチと時間をずらす）。
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.SKIP_WHEN_DISABLED,
            gateKeys = {"FEATURE_RECRUITMENT_ENABLED", "FEATURE_EXTENDED_SCOPE_ENABLED"},
            reason = "終了 24h 経過という時刻条件のみで検出するため、止めても再開後の初回実行で同じ参加者を仮マークし直せる")
    @BatchEndpoint(name = "recruitment-no-show-detect-hourly", description = "終了 24h 経過した CONFIRMED 参加者を毎時 30 分に NO_SHOW 仮マークする")
    @Scheduled(cron = "0 30 * * * *")
    @SchedulerLock(name = "recruitment-no-show-detect-batch", lockAtMostFor = "2h", lockAtLeastFor = "5m")
    @Transactional
    public void detectNoShows() {
        final int CHUNK_SIZE = 500;
        LocalDateTime threshold = LocalDateTime.now().minusHours(24);
        int detected = 0;

        // autoNoShowDetection=true の設定をチャンク処理で走査（500件ずつページング取得）
        Pageable pageable = PageRequest.of(0, CHUNK_SIZE);
        Page<RecruitmentPenaltySettingEntity> settingPage;
        do {
            settingPage = settingRepository.findByAutoNoShowDetectionTrue(pageable);
            if (settingPage.isEmpty()) {
                break;
            }

            for (RecruitmentPenaltySettingEntity setting : settingPage.getContent()) {
                // このスコープの終了済み募集で CONFIRMED のままの参加者を抽出
                List<RecruitmentParticipantEntity> targets =
                        participantRepository.findConfirmedInEndedListings(
                                setting.getScopeType(), setting.getScopeId(), threshold);

                for (RecruitmentParticipantEntity participant : targets) {
                    // 既に NO_SHOW 記録があればスキップ
                    if (noShowRepository.findByParticipantId(participant.getId()).isPresent()) {
                        continue;
                    }

                    // NO_SHOW マーク（仮マーク = confirmed=false）
                    participant.markNoShow();
                    participantRepository.save(participant);

                    RecruitmentNoShowRecordEntity record = RecruitmentNoShowRecordEntity.builder()
                            .participantId(participant.getId())
                            .listingId(participant.getListingId())
                            .userId(participant.getUserId())
                            .reason(NoShowReason.AUTO_DETECTED)
                            .recordedBy(null)
                            .build();
                    RecruitmentNoShowRecordEntity saved = noShowRepository.save(record);
                    eventPublisher.publishEvent(new RecruitmentNoShowNotificationEvent(
                            saved.getId(), participant.getListingId(), participant.getUserId()));
                    detected++;
                }
            }
            pageable = pageable.next();
        } while (settingPage.hasNext());

        if (detected > 0) {
            log.info("F03.11 Phase5b NO_SHOW自動検出バッチ: detected={}件", detected);
        }
    }
}
