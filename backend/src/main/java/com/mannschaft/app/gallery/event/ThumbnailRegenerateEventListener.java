package com.mannschaft.app.gallery.event;

import com.mannschaft.app.admin.entity.BatchJobLogEntity;
import com.mannschaft.app.admin.service.BatchJobLogService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.entity.PhotoEntity;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
import com.mannschaft.app.gallery.repository.PhotoRepository;
import com.mannschaft.app.gallery.service.GalleryThumbnailService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.List;

/**
 * サムネイル一括再生成イベントリスナー。
 * トランザクションコミット後に非同期でサムネイルを再生成する。
 * 動画ファイルはサムネイル再生成をスキップする。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ThumbnailRegenerateEventListener {

    private final PhotoRepository photoRepository;
    private final PhotoAlbumRepository albumRepository;
    private final GalleryThumbnailService thumbnailService;
    private final BatchJobLogService batchJobLogService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。サムネイルの再生成。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handleThumbnailRegenerate(ThumbnailRegenerateEvent event) {
        log.info("サムネイル再生成ジョブ開始: jobId={}", event.jobId());

        BatchJobLogEntity jobLog = batchJobLogService.startJob("regenerate-thumbnails:" + event.jobId());

        try {
            List<PhotoEntity> photos = resolveTargetPhotos(event);
            // 処理件数は実際に作った件数。動画・台帳と一致しない写真などの対象外は数えず、ログにだけ出す。
            int processedCount = 0;
            int skippedCount = 0;

            for (PhotoEntity photo : photos) {
                try {
                    if (thumbnailService.generate(photo.getId())) {
                        processedCount++;
                    } else {
                        skippedCount++;
                    }
                } catch (Exception e) {
                    log.warn("サムネイル再生成失敗: photoId={}", photo.getId(), e);
                }
            }

            batchJobLogService.completeJob(jobLog, processedCount);
            log.info("サムネイル再生成ジョブ完了: jobId={}, processed={}, skipped={}, total={}",
                    event.jobId(), processedCount, skippedCount, photos.size());

        } catch (Exception e) {
            log.error("サムネイル再生成ジョブ失敗: jobId={}", event.jobId(), e);
            batchJobLogService.failJob(jobLog, e.getMessage());
        }
    }

    private List<PhotoEntity> resolveTargetPhotos(ThumbnailRegenerateEvent event) {
        List<Long> albumIds;
        if (event.teamId() != null) {
            albumIds = albumRepository.findByTeamIdOrderByCreatedAtDesc(event.teamId())
                    .stream().map(PhotoAlbumEntity::getId).toList();
        } else if (event.organizationId() != null) {
            albumIds = albumRepository.findByOrganizationIdOrderByCreatedAtDesc(event.organizationId())
                    .stream().map(PhotoAlbumEntity::getId).toList();
        } else {
            return photoRepository.findAll();
        }

        return albumIds.stream()
                .flatMap(albumId -> photoRepository.findByAlbumIdOrderBySortOrder(albumId).stream())
                .toList();
    }
}
