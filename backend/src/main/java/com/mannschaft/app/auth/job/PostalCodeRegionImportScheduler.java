package com.mannschaft.app.auth.job;

import com.mannschaft.app.admin.batch.BatchEndpoint;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.auth.service.UserRegionCodeBackfillBatchService;
import com.mannschaft.app.postal.KenAllDownloadImportService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 日本郵便 KEN_ALL（郵便番号→地方公共団体コード）の月次取り込みと、利用者の地域コードへの反映
 * （CMP-261216-1824）。反映先が users のため auth に置く（postal は他モジュールに依存しない）。
 *
 * <p>{@code postal.region.ken-all.cron}（既定: 毎月 5 日 03:00）で実行する。失敗時は ERROR ログを残して
 * 例外を送出し（バッチ履歴に失敗として残る）、{@code ./gradlew importPostalCodeRegions} か管理画面の
 * バッチ実行で再実行する。取り込みに成功すると続けて {@code user-region-code-backfill} が動く。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PostalCodeRegionImportScheduler {

    private final KenAllDownloadImportService importService;
    private final UserRegionCodeBackfillBatchService backfillBatchService;

    /** 月次取り込みバッチ。 */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。日本郵便の郵便番号データの取り込みであり、再開後の実行で最新版を取り込み直せる。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @BatchEndpoint(name = "postal-code-region-import-monthly",
            description = "日本郵便の郵便番号データ（地方公共団体コード）を毎月 1 回取り込み（デフォルト 5 日 03:00）")
    @Scheduled(cron = "${postal.region.ken-all.cron:0 0 3 5 * ?}")
    @SchedulerLock(name = "postalCodeRegionImportMonthly", lockAtLeastFor = "PT1M", lockAtMostFor = "PT4H")
    public void runMonthlyImport() {
        try {
            importService.downloadAndImport();
            // 取り込みはコミット済み。件数の増減によらず利用者の地域へ反映する。
            backfillBatchService.execute();
        } catch (RuntimeException e) {
            log.error("KEN_ALL 月次取り込み失敗: {}", e.getMessage(), e);
            throw e;
        }
    }
}
