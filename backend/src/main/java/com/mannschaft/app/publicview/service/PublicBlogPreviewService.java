package com.mannschaft.app.publicview.service;

import com.mannschaft.app.publicview.dto.PublicBlogPreviewResponse;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * ブログ記事プレビュー閲覧サービス（CMP-261202-1736）。
 *
 * <p><b>試練段階のスタブ</b>: テストを書くための型だけを置く。実装は出陣で入れる。</p>
 */
@Service
public class PublicBlogPreviewService {

    /**
     * 平文トークンから下書きの内容を引く。
     *
     * @param token 平文トークン
     * @param now   有効期限の判定基準時刻（テストで固定するために引数で受ける）
     */
    public PublicBlogPreviewResponse getPreview(String token, LocalDateTime now) {
        throw new UnsupportedOperationException("CMP-261202-1736 未実装");
    }
}
