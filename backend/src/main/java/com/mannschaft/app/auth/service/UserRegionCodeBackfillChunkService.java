package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 地域コードのバックフィル（{@link UserRegionCodeBackfillBatchService}）のチャンク単位処理（CMP-261216-1824）。
 *
 * <p>書き込みは {@link UserRegionCodeTxService#write} でチャンクごとに独立コミットする。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserRegionCodeBackfillChunkService {

    private final UserRepository userRepository;
    private final UserRegionCodeService userRegionCodeService;

    /**
     * 1 チャンク分（id がカーソルより大きい、郵便番号か地域コードを持つ利用者）の地域4列を再計算する。
     *
     * @param cursor   直前チャンクの最終 id（初回は 0）
     * @param pageSize 1 チャンクあたりの取得件数
     * @return 本チャンクの処理結果
     */
    public ChunkResult processChunk(Long cursor, int pageSize) {
        List<Long> ids = userRepository.findRegionCodeBackfillCandidateIds(cursor, Limit.of(pageSize));
        if (ids.isEmpty()) {
            return new ChunkResult(cursor, 0, 0, 0, 0);
        }
        int failedCount = 0;
        int skippedCount = 0;
        try {
            UserRegionCodeService.Outcome outcome = userRegionCodeService.recompute(ids);
            failedCount = outcome.failedCount();
            skippedCount = outcome.skippedCount();
        } catch (RuntimeException e) {
            // ロック待ちタイムアウト等でチャンクごと失敗した場合は1行ずつやり直し、失敗行だけを残して進む。
            log.warn("地域コードのチャンク再計算に失敗（1行ずつやり直す）: cursor={}, error={}", cursor, e.getMessage(), e);
            for (Long id : ids) {
                try {
                    UserRegionCodeService.Outcome outcome = userRegionCodeService.recompute(List.of(id));
                    failedCount += outcome.failedCount();
                    skippedCount += outcome.skippedCount();
                } catch (RuntimeException rowError) {
                    log.error("地域コードの再計算に失敗: userId={}", id, rowError);
                    failedCount++;
                }
            }
        }
        return new ChunkResult(ids.get(ids.size() - 1), ids.size(), ids.size() - failedCount - skippedCount,
                failedCount, skippedCount);
    }

    /**
     * 1 チャンクの処理結果。
     *
     * @param newCursor      本チャンクで検査済みの最終 id
     * @param processedCount 取得した件数
     * @param successCount   再計算できた件数
     * @param failedCount    失敗した件数（郵便番号の復号失敗・DB の失敗など）
     * @param skippedCount   処理中に値が変わったため飛ばした件数
     */
    public record ChunkResult(long newCursor, int processedCount, int successCount, int failedCount,
                              int skippedCount) {
    }
}
