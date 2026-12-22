package com.mannschaft.app.social.service;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.social.repository.TeamFriendFollowOperationRepository;
import lombok.RequiredArgsConstructor;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 期限切れの操作だけを小分けに削除する。取消世代は保持する。 */
@Component
@RequiredArgsConstructor
public class TeamFriendFollowOperationCleanupJob {

    private final TeamFriendFollowOperationRepository operations;

    @BatchEndpoint(name = "team-friend-follow-operation-cleanup", description = "期限から24時間を過ぎたフレンド操作を毎分最大1000件削除")
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "期限切れのフレンド操作の主体IDを保持期間に沿って削除する")
    @Scheduled(cron = "0 * * * * *", zone = "UTC")
    @SchedulerLock(name = "teamFriendFollowOperationCleanup", lockAtMostFor = "PT2M", lockAtLeastFor = "PT45S")
    @Transactional
    public void cleanupExpiredOperations() {
        operations.purgeExpiredBatch();
    }
}
