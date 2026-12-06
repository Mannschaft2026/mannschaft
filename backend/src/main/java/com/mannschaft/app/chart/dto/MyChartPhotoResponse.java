package com.mannschaft.app.chart.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.LocalDateTime;

/**
 * マイカルテ（顧客本人向け）の写真レスポンスDTO（CMP-261205-2113 M-3）。
 *
 * <p>顧客へ共有済み（{@code is_shared_to_customer = true}）の写真だけを返す。管理者向けの
 * {@link ChartPhotoResponse} と違い、元のファイル名・サイズ・スタッフのメモ・共有フラグは返さない。</p>
 */
@Getter
@RequiredArgsConstructor
public class MyChartPhotoResponse {

    private final Long id;
    private final String photoType;
    private final String signedUrl;
    private final LocalDateTime signedUrlExpiresAt;
}
