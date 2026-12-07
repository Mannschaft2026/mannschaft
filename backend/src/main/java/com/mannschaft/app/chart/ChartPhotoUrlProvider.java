package com.mannschaft.app.chart;

import java.time.LocalDateTime;

/**
 * カルテ写真の署名付き URL を生成するインターフェース。
 */
public interface ChartPhotoUrlProvider {

    /**
     * R2 キーからアクセス URL を生成する。
     * プライベートストレージへの短時間の署名付き URL を返す。
     *
     * @param r2Key R2 オブジェクトキー
     * @return アクセス URL
     */
    String generateSignedUrl(String r2Key);

    /**
     * 署名付きURLの有効期限を取得する。
     *
     * @return 有効期限（15分後）
     */
    LocalDateTime getExpiresAt();
}
