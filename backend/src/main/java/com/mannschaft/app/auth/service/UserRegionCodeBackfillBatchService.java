package com.mannschaft.app.auth.service;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * users の地域4列（prefecture_code / city_code とその hash）を郵便番号から再計算するバックフィル（CMP-261216-1824）。
 *
 * <p>郵便番号か地域コードを持つ全利用者を対象にする（地域が NULL の行だけに絞らない。マスタ更新後の再実行で直るように）。
 * 冪等。{@link UserBirthYearBackfillBatchService} と同じ形で、id キーセットのチャンクごとに
 * {@link UserRegionCodeBackfillChunkService#processChunk} を独立コミットし、行単位の失敗は記録して継続する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserRegionCodeBackfillBatchService {

    /** 1 チャンクあたりの取得件数。 */
    static final int PAGE_SIZE = 500;

    private final UserRegionCodeBackfillChunkService chunkService;

    /** 再計算を完走するまでチャンク処理を繰り返す。 */
    @BatchEndpoint(name = "user-region-code-backfill",
            description = "郵便番号を持つ全ユーザーの都道府県・市区町村コード（広告の地域セグメント用）を再計算する（冪等・再実行可）")
    public void execute() {
        log.info("[UserRegionCodeBackfill] 開始");

        long cursor = 0L;
        long totalProcessed = 0;
        long totalSuccess = 0;
        long totalFailed = 0;
        long totalSkipped = 0;

        while (true) {
            UserRegionCodeBackfillChunkService.ChunkResult result = chunkService.processChunk(cursor, PAGE_SIZE);
            if (result.processedCount() == 0) {
                break;
            }
            cursor = result.newCursor();
            totalProcessed += result.processedCount();
            totalSuccess += result.successCount();
            totalFailed += result.failedCount();
            totalSkipped += result.skippedCount();
            if (result.processedCount() < PAGE_SIZE) {
                break;
            }
        }

        log.info("[UserRegionCodeBackfill] 完了: 処理件数={}, 成功={}, 失敗={}, 値が変わり飛ばした={}",
                totalProcessed, totalSuccess, totalFailed, totalSkipped);
    }
}
