package com.mannschaft.app.gallery.event;

import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.gallery.service.GalleryThumbnailService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 写真アップロード後のサムネイル自動生成リスナー。
 * トランザクションコミット後に非同期でWebPサムネイルを生成し、PhotoEntityを更新する。
 * 動画ファイルはサムネイル自動生成をスキップする。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PhotoUploadEventListener {

    private final GalleryThumbnailService thumbnailService;

    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。写真アップロード後のサムネイル生成。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @Async("event-pool")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void handlePhotoUpload(PhotoUploadEvent event) {
        log.info("サムネイル自動生成開始: photoIds={}", event.photoIds());

        // トランザクションは写真1枚ごとに GalleryThumbnailService が開く（1枚の失敗が他の写真を巻き込まない）。
        int createdCount = 0;
        int skippedCount = 0;
        for (Long photoId : event.photoIds()) {
            try {
                if (thumbnailService.generate(photoId)) {
                    createdCount++;
                } else {
                    skippedCount++;
                }
            } catch (Exception e) {
                log.warn("サムネイル生成失敗: photoId={}", photoId, e);
            }
        }

        log.info("サムネイル自動生成完了: created={}, skipped={}, total={}",
                createdCount, skippedCount, event.photoIds().size());
    }
}
