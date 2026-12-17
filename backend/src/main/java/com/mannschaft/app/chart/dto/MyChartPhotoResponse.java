package com.mannschaft.app.chart.dto;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.time.Instant;

/**
 * マイカルテ（顧客本人向け）の写真レスポンスDTO（CMP-261205-2113 M-3）。
 *
 * <p>顧客へ共有済み（{@code is_shared_to_customer = true}）の写真だけを返す。管理者向けの
 * {@link ChartPhotoResponse} と違い、元のファイル名・サイズ・スタッフのメモ・共有フラグは返さない。</p>
 *
 * <p>署名 URL の有効期限は「起きた瞬間」なので {@link Instant} で返す
 * （時刻方針 docs/architecture/datetime_policy_utc_instant_vs_wallclock.md。JSON は UTC の ISO 8601）。</p>
 */
@Getter
@RequiredArgsConstructor
public class MyChartPhotoResponse {

    private final Long id;
    private final String photoType;
    private final String signedUrl;
    /** 署名 URL の有効期限（起きた瞬間）。 */
    private final Instant signedUrlExpiresAt;
}
