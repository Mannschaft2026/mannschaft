package com.mannschaft.app.auth.event;

import com.mannschaft.app.auth.service.UserRegionCodeBackfillBatchService;
import com.mannschaft.app.common.backgroundgate.BackgroundFeatureMode;
import com.mannschaft.app.common.backgroundgate.BackgroundFeaturePolicy;
import com.mannschaft.app.postal.event.PostalCodeRegionImportedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 郵便番号マスタの取り込み完了を受けて、利用者の地域コードへ反映する（CMP-261216-1824）。
 *
 * <p>同期で実行する（{@code ./gradlew importPostalCodeRegions} が JVM を終える前に完了させ、
 * 反映の失敗を取り込みの呼び出し元へ伝えるため）。</p>
 */
@Component
@RequiredArgsConstructor
public class PostalCodeRegionImportedListener {

    private final UserRegionCodeBackfillBatchService backfillBatchService;

    /**
     * {@code user-region-code-backfill} を起動する。
     *
     * @param event 取り込み完了イベント
     */
    @BackgroundFeaturePolicy(mode = BackgroundFeatureMode.ALWAYS,
            reason = "対応する gate_key が無く停止条件を宣言できないため常時実行する。郵便番号マスタ更新に伴う広告地域コードの再計算。機能単位の閉栓が要るようになった時点で gate_key の発行から検討すること")
    @EventListener
    public void onImported(PostalCodeRegionImportedEvent event) {
        backfillBatchService.execute();
    }
}
