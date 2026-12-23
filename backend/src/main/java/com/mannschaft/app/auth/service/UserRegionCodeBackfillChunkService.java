package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.postal.PostalRegionCodeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 地域コードのバックフィル（{@link UserRegionCodeBackfillBatchService}）のチャンク単位処理（CMP-261216-1824）。
 *
 * <p><b>試練骨格</b>: 本体は出陣で実装する。現状は何も処理しない。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UserRegionCodeBackfillChunkService {

    private final UserRepository userRepository;
    private final PostalRegionCodeService postalRegionCodeService;

    /**
     * 1 チャンク分（id がカーソルより大きい、郵便番号を持つ利用者）の地域4列を再計算する。
     *
     * @param cursor   直前チャンクの最終 id（初回は 0）
     * @param pageSize 1 チャンクあたりの取得件数
     * @return 本チャンクの処理結果
     */
    @Transactional
    public ChunkResult processChunk(Long cursor, int pageSize) {
        // 試練骨格: 出陣で実装する。
        return new ChunkResult(cursor, 0, 0, 0);
    }

    /**
     * 1 チャンクの処理結果。
     *
     * @param newCursor      本チャンクで検査済みの最終 id
     * @param processedCount 取得した件数
     * @param successCount   再計算できた件数
     * @param failedCount    失敗した件数（郵便番号の復号失敗など）
     */
    public record ChunkResult(long newCursor, int processedCount, int successCount, int failedCount) {
    }
}
